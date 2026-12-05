#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""upchunk 分片上传服务 - Python 版本（等价实现 index.php）"""

import json
import mimetypes
import os
import re
import shutil
import struct
import sys
import time
import uuid
import zipfile
from datetime import datetime
from email.parser import BytesParser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

try:
    import msvcrt
except ImportError:
    msvcrt = None
try:
    import fcntl
except ImportError:
    fcntl = None

BASE_DIR = Path(__file__).resolve().parent
CHUNKS_ROOT = BASE_DIR / "uploads" / "chunks"
UPLOAD_ROOT = BASE_DIR / "uploads"

MERGE_CLAIM_TTL = 600
ORPHAN_TTL = 86400
PRODUCT_ORPHAN_TTL = 86400
IDLE_TTL = 86400
CLAIM_HEARTBEAT = 30
GC_DIR_BUDGET = 500

MD5_RE = re.compile(r"^[a-fA-F0-9]{32}$")
LOWER_MD5_RE = re.compile(r"^[a-f0-9]{32}$")
PRODUCT_RE = re.compile(r"^([a-f0-9]{32})[@.][a-z0-9]{1,10}$")
CHUNK_INDEX_RE = re.compile(r"^(?:0|[1-9][0-9]*)$")
EXT_RE = re.compile(r"^[a-z0-9]{1,10}$")

ALLOWED_EXT = {
    "mp4", "mkv", "mov", "avi", "webm", "flv", "wmv", "m4v", "ts", "3gp",
    "mp3", "m4a", "aac", "wav", "flac", "ogg",
    "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic",
    "pdf", "zip", "7z", "rar", "txt", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
    "apk", "bin", "json", "xml", "md", "log", "csv", "tar", "gz", "bz2", "xz",
}

MIME_EXT_MAP = {
    "video/mp4": "mp4", "video/x-m4v": "m4v", "video/x-matroska": "mkv",
    "video/quicktime": "mov", "video/x-msvideo": "avi", "video/webm": "webm",
    "video/ogg": "ogg", "video/x-flv": "flv", "video/x-ms-wmv": "wmv",
    "video/x-ms-asf": "wmv", "video/mp2t": "ts", "video/3gpp": "3gp",
    "audio/3gpp": "3gp", "audio/mpeg": "mp3", "audio/mp4": "m4a",
    "audio/x-m4a": "m4a", "audio/aac": "aac", "audio/x-aac": "aac",
    "audio/x-hx-aac-adts": "aac", "audio/wav": "wav", "audio/x-wav": "wav",
    "audio/flac": "flac", "audio/x-flac": "flac", "audio/ogg": "ogg",
    "image/jpeg": "jpg", "image/png": "png", "image/gif": "gif",
    "image/webp": "webp", "image/bmp": "bmp", "image/x-ms-bmp": "bmp",
    "image/heic": "heic", "image/heif": "heic", "application/pdf": "pdf",
    "application/zip": "zip", "application/x-7z-compressed": "7z",
    "application/x-rar": "rar", "application/xml": "xml", "application/json": "json",
    "application/vnd.rar": "rar", "text/plain": "txt", "application/msword": "doc",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document": "docx",
    "application/vnd.ms-excel": "xls",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": "xlsx",
    "application/vnd.ms-powerpoint": "ppt",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation": "pptx",
    "application/vnd.android.package-archive": "apk",
}


class RespondError(Exception):
    def __init__(self, status, data):
        super().__init__(str(data))
        self.status = status
        self.data = data


def respond(status, data):
    raise RespondError(status, data)


def to_int(value):
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, str) and re.fullmatch(r"[+-]?\d+", value.strip()):
        try:
            return int(value.strip())
        except ValueError:
            return None
    return None


def unique_id():
    return "%s-%d" % (uuid.uuid4().hex, time.time_ns())


def exists(path):
    return os.path.exists(path)


def is_file(path):
    return os.path.isfile(path)


def is_dir(path):
    return os.path.isdir(path)


def file_size(path):
    try:
        return os.path.getsize(path)
    except OSError:
        return None


def file_mtime(path):
    try:
        return os.path.getmtime(path)
    except OSError:
        return None


def touch(path, when=None):
    try:
        with open(path, "ab"):
            pass
        if when is not None:
            os.utime(path, (when, when))
        else:
            os.utime(path, None)
        return True
    except OSError:
        return False


def read_file_text(path):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return f.read()
    except (OSError, UnicodeDecodeError):
        return None


def write_file_text(path, content):
    try:
        with open(path, "w", encoding="utf-8") as f:
            f.write(content)
        return True
    except OSError:
        return False


def unlink(path):
    try:
        os.unlink(path)
        return True
    except OSError:
        return False


def rename(src, dst):
    try:
        os.replace(src, dst)
        return True
    except OSError:
        try:
            os.rename(src, dst)
            return True
        except OSError:
            return False


def ensure_dir(path):
    if is_dir(path):
        return True
    try:
        os.makedirs(path, mode=0o755, exist_ok=True)
        return True
    except OSError:
        return is_dir(path)


def glob_files(directory, pattern):
    try:
        from fnmatch import fnmatch
        return [str(p) for p in sorted(Path(directory).iterdir()) if fnmatch(p.name, pattern)]
    except OSError:
        return []


def write_atomically(path, content):
    temp_path = str(path) + "." + unique_id() + ".tmp"
    try:
        with open(temp_path, "w", encoding="utf-8") as f:
            f.write(content)
    except OSError:
        unlink(temp_path)
        return False
    if rename(temp_path, str(path)):
        return True
    if unlink(str(path)) and rename(temp_path, str(path)):
        return True
    unlink(temp_path)
    return False


class LockHandle:
    def __init__(self, path):
        self.path = path
        self.fh = None

    def acquire(self, blocking=True):
        self.fh = open(self.path, "r+b" if os.path.exists(self.path) else "w+b")
        if self.fh.tell() == 0 and os.path.getsize(self.path) == 0:
            self.fh.write(b"\0")
            self.fh.flush()
        self.fh.seek(0)
        if msvcrt:
            try:
                msvcrt.locking(self.fh.fileno(), msvcrt.LK_LOCK if blocking else msvcrt.LK_NBLCK, 1)
                return True
            except OSError:
                self.close()
                return False
        if fcntl:
            try:
                fcntl.flock(self.fh.fileno(), fcntl.LOCK_EX | (0 if blocking else fcntl.LOCK_NB))
                return True
            except OSError:
                self.close()
                return False
        return True

    def release(self):
        if self.fh is None:
            return
        try:
            if msvcrt:
                self.fh.seek(0)
                msvcrt.locking(self.fh.fileno(), msvcrt.LK_UNLCK, 1)
            elif fcntl:
                fcntl.flock(self.fh.fileno(), fcntl.LOCK_UN)
        except OSError:
            pass
        self.close()

    def close(self):
        if self.fh is not None:
            try:
                self.fh.close()
            except OSError:
                pass
            self.fh = None


def read_json(path):
    raw = read_file_text(path)
    if raw is None or raw == "":
        return None
    try:
        data = json.loads(raw)
    except (ValueError, TypeError):
        return None
    return data if isinstance(data, dict) else None


def read_merge_marker(session_dir):
    path = os.path.join(session_dir, ".done")
    if not is_file(path):
        return None
    data = read_json(path)
    if not data or not data.get("fileName") or "fileSize" not in data:
        return None
    return data


def read_merge_marker_state(session_dir):
    path = os.path.join(session_dir, ".done")
    if not exists(path):
        return None
    data = read_json(path)
    if not data or not data.get("fileName") or "fileSize" not in data:
        return False
    return data


def read_merge_claim(session_dir):
    path = os.path.join(session_dir, ".merging")
    if not is_file(path):
        return None
    data = read_json(path)
    if not data or not data.get("token") or "at" not in data:
        return None
    return data


def claim_age(session_dir, claim):
    at = to_int(claim.get("at")) or 0
    mtime = file_mtime(os.path.join(session_dir, ".merging"))
    if mtime is not None and mtime > at:
        at = mtime
    age = time.time() - at
    return age if age > 0 else 0


def release_merge_claim(session_dir, token):
    claim = read_merge_claim(session_dir)
    if claim and claim.get("token") == token:
        unlink(os.path.join(session_dir, ".merging"))


def abandon_claim(session_dir, lock_path, token, total_chunks):
    for _ in range(5):
        lock = LockHandle(lock_path)
        if lock.acquire(blocking=False):
            release_merge_claim(session_dir, token)
            lock.release()
            return
        time.sleep(0.2)
    claim_path = os.path.join(session_dir, ".merging")
    claim = read_merge_claim(session_dir)
    if claim and claim.get("token") == token:
        write_file_text(claim_path, json.dumps({
            "token": token, "at": 0, "totalChunks": total_chunks
        }, ensure_ascii=False))
        touch(claim_path, time.time() - MERGE_CLAIM_TTL - 1)


def wait_merged_result(session_dir, upload_root, file_md5, times=8):
    for _ in range(times):
        time.sleep(0.5)
        done = read_merge_marker(session_dir)
        if done:
            final_path = os.path.join(upload_root, done["fileName"])
            size = file_size(final_path)
            if is_file(final_path) and size is not None and size == to_int(done["fileSize"]):
                return merge_ok_result(file_md5, done["fileName"], size, "分片已合并, 无需重复合并")
        if read_merge_claim(session_dir) is None:
            return None
    return None


def merge_ok_result(file_md5, file_name, size, message):
    return {
        "success": 1, "fileMd5": file_md5, "fileName": file_name,
        "filePath": "uploads/" + file_name, "fileSize": size, "message": message,
    }


def sniff_mime_type(path):
    try:
        with open(path, "rb") as f:
            head = f.read(8192)
    except OSError:
        return ""
    if not head:
        return ""
    if head[:4] == b"%PDF":
        return "application/pdf"
    if head[:4] == b"PK\x03\x04" or head[:4] == b"PK\x05\x06":
        return "application/zip"
    if head[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if head[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if head[:6] in (b"GIF87a", b"GIF89a"):
        return "image/gif"
    if head[:4] == b"RIFF" and head[8:12] == b"WEBP":
        return "image/webp"
    if head[:2] == b"BM":
        return "image/bmp"
    if len(head) >= 12 and head[4:8] == b"ftyp":
        brand = head[8:12]
        if brand in (b"M4V ", b"isom", b"iso2", b"mp42"):
            return "video/mp4"
        if brand in (b"M4A ", b"mp4a"):
            return "audio/mp4"
        return "video/mp4"
    if head[:4] == b"\x1a\x45\xdf\xa3":
        return "video/x-matroska"
    if head[:4] == b"OggS":
        return "audio/ogg"
    if head[:4] == b"fLaC":
        return "audio/flac"
    if head[:3] == b"ID3" or (len(head) >= 2 and head[0] == 0xFF and (head[1] & 0xE0) == 0xE0):
        return "audio/mpeg"
    if head[:4] == b"Rar!":
        return "application/vnd.rar"
    if head[:6] == b"7z\xbc\xaf'\x1c":
        return "application/x-7z-compressed"
    if head[:2] == b"PK":
        return "application/zip"
    if head[:5] == b"<?xml" or head[:5] == b"\xef\xbb\xbf<?":
        return "application/xml"
    guessed, _ = mimetypes.guess_type("probe" + (mimetypes.guess_extension("") or ""))
    try:
        sample = head.decode("utf-8")
        if sample and all(ch.isprintable() or ch in "\r\n\t" for ch in sample[:512]):
            return "text/plain"
    except UnicodeDecodeError:
        pass
    return guessed or ""


def sniff_ooxml_ext(path):
    if not zipfile.is_zipfile(path):
        return ""
    try:
        with zipfile.ZipFile(path) as zf:
            names = set(zf.namelist())
            if len(names) > 5000 or "[Content_Types].xml" not in names:
                return ""
            if "word/document.xml" in names:
                return "docx"
            if "xl/workbook.xml" in names:
                return "xlsx"
            if "ppt/presentation.xml" in names:
                return "pptx"
    except (OSError, zipfile.BadZipFile):
        pass
    return ""


def build_merged_file_name(file_md5, original_name, probe_path=None):
    ext = ""
    if original_name:
        extension_base = original_name.rstrip(". \t")
        dot = extension_base.rfind(".")
        if 0 <= dot < len(extension_base) - 1:
            ext = extension_base[dot + 1:].lower()
        if not EXT_RE.fullmatch(ext):
            ext = ""
    if ext not in ALLOWED_EXT:
        ext = ""
        if probe_path and is_file(probe_path):
            mime = sniff_mime_type(probe_path)
            if not mime:
                print("upchunk: mime sniff failed, ext fallback to bin: " + probe_path,
                      file=sys.stderr)
            elif mime in MIME_EXT_MAP:
                ext = MIME_EXT_MAP[mime]
                if mime == "application/zip":
                    ooxml = sniff_ooxml_ext(probe_path)
                    if ooxml:
                        ext = ooxml
        if ext not in ALLOWED_EXT:
            ext = "bin"
    return file_md5 + "." + ext


def run_gc(chunks_root, upload_root, force=False):
    throttle_path = os.path.join(chunks_root, ".gc")
    if not force:
        last_gc = file_mtime(throttle_path)
        if last_gc is not None and last_gc > time.time() - 3600:
            return
    if not ensure_dir(chunks_root):
        return
    touch(throttle_path)

    now = time.time()
    trash_root = os.path.join(chunks_root, ".trash")
    if not ensure_dir(trash_root):
        return

    for stale_dir in glob_files(trash_root, "*"):
        if not is_dir(stale_dir):
            continue
        stale_time = file_mtime(stale_dir)
        if stale_time is None or stale_time > now - 3600:
            continue
        for stale_file in glob_files(stale_dir, ".*"):
            if is_file(stale_file):
                unlink(stale_file)
        try:
            os.rmdir(stale_dir)
        except OSError:
            pass

    for orphan_merge_path in glob_files(upload_root, ".*.merge"):
        orphan_time = file_mtime(orphan_merge_path)
        if orphan_time is not None and orphan_time < now - ORPHAN_TTL:
            unlink(orphan_merge_path)

    product_names = []
    for candidate in glob_files(upload_root, "*"):
        if not is_file(candidate):
            continue
        name = os.path.basename(candidate)
        if PRODUCT_RE.fullmatch(name):
            product_names.append(name)
    product_names.sort()
    product_total = len(product_names)
    product_cursor_path = os.path.join(chunks_root, ".gc-file-cursor")
    product_start = 0
    cursor = read_file_text(product_cursor_path)
    if product_total > 0 and cursor:
        try:
            product_start = (product_names.index(cursor.strip()) + 1) % product_total
        except ValueError:
            pass
    file_budget = GC_DIR_BUDGET
    for product_order in range(product_total):
        if file_budget <= 0:
            break
        file_budget -= 1
        product_name = product_names[(product_order + product_start) % product_total]
        write_file_text(product_cursor_path, product_name)
        matched = PRODUCT_RE.fullmatch(product_name)
        if not matched:
            continue
        orphan_product_path = os.path.join(upload_root, product_name)
        product_time = file_mtime(orphan_product_path)
        if product_time is None or product_time > now - PRODUCT_ORPHAN_TTL:
            continue
        product_session_dir = os.path.join(chunks_root, matched.group(1))
        if not is_dir(product_session_dir):
            continue
        product_lock = LockHandle(os.path.join(product_session_dir, ".lock"))
        if not product_lock.acquire(blocking=False):
            continue
        try:
            claim = read_merge_claim(product_session_dir)
            product_merging = claim is not None and claim_age(product_session_dir, claim) < MERGE_CLAIM_TTL
            done_state = read_merge_marker_state(product_session_dir)
            product_referenced = isinstance(done_state, dict) and done_state.get("fileName") == product_name
            product_replaced = False
            if isinstance(done_state, dict) and not product_referenced:
                replaced_path = os.path.join(upload_root, done_state["fileName"])
                size = file_size(replaced_path)
                product_replaced = is_file(replaced_path) and size is not None and size == to_int(done_state["fileSize"])
            product_time = file_mtime(orphan_product_path)
            removable = (not product_merging and not product_referenced
                         and (done_state is None or product_replaced)
                         and product_time is not None and product_time <= now - PRODUCT_ORPHAN_TTL)
            if removable:
                unlink(orphan_product_path)
        finally:
            product_lock.release()

    session_names = []
    for candidate in glob_files(chunks_root, "*"):
        if is_dir(candidate) and LOWER_MD5_RE.fullmatch(os.path.basename(candidate)):
            session_names.append(os.path.basename(candidate))
    session_names.sort()
    session_total = len(session_names)
    session_cursor_path = os.path.join(chunks_root, ".gc-cursor")
    session_start = 0
    cursor = read_file_text(session_cursor_path)
    if session_total > 0 and cursor:
        try:
            session_start = (session_names.index(cursor.strip()) + 1) % session_total
        except ValueError:
            pass
    budget = GC_DIR_BUDGET
    for session_order in range(session_total):
        if budget <= 0:
            break
        budget -= 1
        session_name = session_names[(session_order + session_start) % session_total]
        write_file_text(session_cursor_path, session_name)
        session_dir = os.path.join(chunks_root, session_name)
        if not is_dir(session_dir) or not LOWER_MD5_RE.fullmatch(os.path.basename(session_dir)):
            continue
        session_lock = LockHandle(os.path.join(session_dir, ".lock"))
        if not session_lock.acquire(blocking=False):
            continue
        try:
            claim = read_merge_claim(session_dir)
            if claim is not None and claim_age(session_dir, claim) < MERGE_CLAIM_TTL:
                for live_tmp in glob_files(session_dir, ".*.tmp"):
                    tmp_time = file_mtime(live_tmp)
                    if tmp_time is not None and tmp_time < now - ORPHAN_TTL:
                        unlink(live_tmp)
                continue
            if claim is not None:
                unlink(os.path.join(session_dir, ".merging"))
            for orphan_tmp in glob_files(session_dir, ".*.tmp"):
                tmp_time = file_mtime(orphan_tmp)
                if tmp_time is not None and tmp_time < now - ORPHAN_TTL:
                    unlink(orphan_tmp)
            done_state = read_merge_marker_state(session_dir)
            if done_state is False:
                continue
            done = done_state
            if done is not None:
                done_final_path = os.path.join(upload_root, done["fileName"])
                done_size = file_size(done_final_path)
                if not is_file(done_final_path) or done_size is None or done_size != to_int(done["fileSize"]):
                    continue
                continue
            has_data = glob_files(session_dir, "*.chunk") or glob_files(session_dir, ".*.tmp")
            session_time = file_mtime(session_dir)
            idle = session_time is not None and session_time <= now - IDLE_TTL
            if has_data or not idle:
                continue
        finally:
            session_lock.release()

        trash_path = os.path.join(trash_root, session_name + "-" + unique_id())
        if not rename(session_dir, trash_path):
            continue
        if glob_files(trash_path, "*.chunk") or glob_files(trash_path, ".*.tmp"):
            rename(trash_path, session_dir)
            continue
        unlink(os.path.join(trash_path, ".lock"))
        try:
            os.rmdir(trash_path)
        except OSError:
            pass


def parse_multipart(body, content_type):
    if not body:
        return None, {}
    m = re.search(r"boundary=(?:\"([^\"]+)\"|([^;]+))", content_type, re.I)
    if not m:
        return None, {}
    boundary = (m.group(1) or m.group(2)).strip().encode("utf-8")
    parts = body.split(b"--" + boundary)
    file_data = None
    fields = {}
    for part in parts:
        if b"Content-Disposition:" not in part:
            continue
        head, sep, data = part.partition(b"\r\n\r\n")
        if not sep:
            continue
        if data.endswith(b"\r\n"):
            data = data[:-2]
        name_match = re.search(rb'name="([^"]+)"', head, re.I)
        if not name_match:
            continue
        name = name_match.group(1).decode("utf-8", "replace")
        if re.search(rb'name="file"(?:;|\r|$)', head, re.I):
            file_data = data
        else:
            fields[name] = data.decode("utf-8", "replace")
    return file_data, fields


def handle_action(method, params, body, content_type):
    if "multipart/form-data" in content_type:
        _, multipart_fields = parse_multipart(body, content_type)
        for key, value in multipart_fields.items():
            params.setdefault(key, value)
    action = params.get("action")
    file_md5 = params.get("fileMd5")

    if action == "gc":
        run_gc(CHUNKS_ROOT, UPLOAD_ROOT, True)
        respond(200, {"success": 1, "message": "垃圾回收完成"})

    if not isinstance(file_md5, str) or not MD5_RE.fullmatch(file_md5):
        respond(400, {"success": 0, "error": "fileMd5 必须是 32 位十六进制字符串"})
    file_md5 = file_md5.lower()

    run_gc(CHUNKS_ROOT, UPLOAD_ROOT, False)

    session_dir = os.path.join(CHUNKS_ROOT, file_md5)
    if not ensure_dir(session_dir):
        respond(500, {"success": 0, "error": "无法创建分片存储目录"})

    lock_path = os.path.join(session_dir, ".lock")
    lock = LockHandle(lock_path)
    if not lock.acquire(blocking=True):
        respond(500, {"success": False, "error": "无法锁定分片存储目录"})

    try:
        if action == "check":
            uploaded = []
            for chunk_path in glob_files(session_dir, "*.chunk"):
                chunk_index = os.path.basename(chunk_path)[:-6]
                if CHUNK_INDEX_RE.fullmatch(chunk_index):
                    uploaded.append(int(chunk_index))
            uploaded.sort()

            done_marker = read_merge_marker(session_dir)
            if done_marker:
                done_final_path = os.path.join(UPLOAD_ROOT, done_marker["fileName"])
                size = file_size(done_final_path)
                if is_file(done_final_path) and size is not None and size == to_int(done_marker["fileSize"]):
                    respond(200, {
                        "success": 1, "fileMd5": file_md5, "uploadedChunks": uploaded,
                        "merged": True, "fileName": done_marker["fileName"],
                        "filePath": "uploads/" + done_marker["fileName"],
                        "fileSize": size,
                    })
            respond(200, {
                "success": 1, "fileMd5": file_md5,
                "uploadedChunks": uploaded, "merged": False,
            })

        if action == "merge":
            if method != "POST":
                respond(405, {"success": 0, "error": "分片合并仅支持 POST 请求"})
            total_chunks = to_int(params.get("totalChunks"))
            if total_chunks is None or total_chunks < 1:
                respond(400, {"success": 0, "error": "totalChunks 参数无效"})
            max_total_chunks = 20000
            if total_chunks > max_total_chunks:
                respond(400, {"success": 0, "error": "totalChunks 超出上限 " + str(max_total_chunks)})
            original_name = params.get("fileName", "")
            original_name = os.path.basename(original_name.replace("\\", "/")) if isinstance(original_name, str) else ""
            expected_size = to_int(params.get("fileSize"))

            if not ensure_dir(UPLOAD_ROOT):
                respond(500, {"success": 0, "error": "无法创建上传目录"})

            done_marker = read_merge_marker(session_dir)
            if done_marker:
                done_final_path = os.path.join(UPLOAD_ROOT, done_marker["fileName"])
                size = file_size(done_final_path)
                if is_file(done_final_path) and size is not None and size == to_int(done_marker["fileSize"]):
                    respond(200, merge_ok_result(file_md5, done_marker["fileName"], size, "分片已合并, 无需重复合并"))

            claim = read_merge_claim(session_dir)
            if claim is not None and claim_age(session_dir, claim) < MERGE_CLAIM_TTL:
                lock.release()
                lock = None
                merged = wait_merged_result(session_dir, UPLOAD_ROOT, file_md5)
                if merged is not None:
                    respond(200, merged)
                raise RespondError(503, {"success": 0, "fileMd5": file_md5,
                                         "error": "该文件正在合并中, 请稍后重试", "retryAfter": 5})

            chunk_sizes = {}
            missing_chunks = []
            for i in range(total_chunks):
                snapshot_path = os.path.join(session_dir, str(i) + ".chunk")
                snapshot_size = file_size(snapshot_path)
                if snapshot_size is None or snapshot_size <= 0:
                    if len(missing_chunks) < 100:
                        missing_chunks.append(i)
                    continue
                chunk_sizes[i] = snapshot_size
            if missing_chunks:
                if claim is not None:
                    unlink(os.path.join(session_dir, ".merging"))
                respond(200, {
                    "success": 0, "fileMd5": file_md5,
                    "error": "分片不完整, 缺少 " + str(len(missing_chunks)) + " 个分片",
                    "missingChunks": missing_chunks,
                })
            snapshot_bytes = sum(chunk_sizes.values())
            if expected_size is not None and snapshot_bytes != expected_size:
                if claim is not None:
                    unlink(os.path.join(session_dir, ".merging"))
                respond(200, {
                    "success": 0, "fileMd5": file_md5,
                    "error": "分片总大小与客户端声明不一致: 期望 " + str(expected_size) + ", 实际 " + str(snapshot_bytes),
                })

            claim_token = file_md5 + "-" + unique_id()
            write_atomically(os.path.join(session_dir, ".merging"), json.dumps({
                "token": claim_token, "at": int(time.time()), "totalChunks": total_chunks,
            }, ensure_ascii=False))

            lock.release()
            lock = None

            temp_final_path = os.path.join(UPLOAD_ROOT, "." + claim_token + ".merge")
            written_bytes = 0
            copy_error = None
            last_beat = time.time()
            try:
                with open(temp_final_path, "xb") as final_file:
                    for chunk_index, chunk_size in sorted(chunk_sizes.items()):
                        copy_chunk_path = os.path.join(session_dir, str(chunk_index) + ".chunk")
                        try:
                            with open(copy_chunk_path, "rb") as chunk_file:
                                copied_data = chunk_file.read()
                        except OSError:
                            copy_error = "读取分片 " + str(chunk_index) + " 失败, 请重试"
                            break
                        final_file.write(copied_data)
                        copied = len(copied_data)
                        if copied != chunk_size:
                            copy_error = "分片 " + str(chunk_index) + " 在合并过程中被修改, 请重试"
                            break
                        written_bytes += copied
                        if time.time() - last_beat >= CLAIM_HEARTBEAT:
                            beat_claim = read_merge_claim(session_dir)
                            if beat_claim is None or beat_claim.get("token") != claim_token:
                                copy_error = "合并声明已被回收, 请重试"
                                break
                            touch(os.path.join(session_dir, ".merging"))
                            last_beat = time.time()
            except OSError:
                copy_error = copy_error or "无法创建合并文件"

            if copy_error is not None:
                unlink(temp_final_path)
                abandon_claim(session_dir, lock_path, claim_token, total_chunks)
                respond(500, {"success": 0, "fileMd5": file_md5, "error": copy_error})

            lock = LockHandle(lock_path)
            if not lock.acquire(blocking=True):
                unlink(temp_final_path)
                abandon_claim(session_dir, lock_path, claim_token, total_chunks)
                respond(500, {"success": 0, "fileMd5": file_md5, "error": "无法锁定分片存储目录"})

            claim = read_merge_claim(session_dir)
            if claim is None or claim.get("token") != claim_token:
                unlink(temp_final_path)
                respond(503, {"success": 0, "fileMd5": file_md5,
                              "error": "合并期间状态已变化, 请重试", "retryAfter": 5})

            done_marker = read_merge_marker(session_dir)
            if done_marker:
                done_final_path = os.path.join(UPLOAD_ROOT, done_marker["fileName"])
                size = file_size(done_final_path)
                if is_file(done_final_path) and size is not None and size == to_int(done_marker["fileSize"]):
                    unlink(temp_final_path)
                    release_merge_claim(session_dir, claim_token)
                    respond(200, merge_ok_result(file_md5, done_marker["fileName"], size, "分片已合并, 无需重复合并"))

            if written_bytes <= 0:
                unlink(temp_final_path)
                release_merge_claim(session_dir, claim_token)
                respond(200, {"success": 0, "fileMd5": file_md5, "error": "合并结果为空"})
            if expected_size is not None and written_bytes != expected_size:
                unlink(temp_final_path)
                release_merge_claim(session_dir, claim_token)
                respond(200, {
                    "success": 0, "fileMd5": file_md5,
                    "error": "合并后大小与客户端声明不一致: 期望 " + str(expected_size) + ", 实际 " + str(written_bytes),
                })

            final_name = build_merged_file_name(file_md5, original_name, temp_final_path)
            final_path = os.path.join(UPLOAD_ROOT, final_name)
            committed = rename(temp_final_path, final_path)
            if not committed and is_file(final_path):
                unlink(final_path)
                committed = rename(temp_final_path, final_path)
            if not committed:
                release_merge_claim(session_dir, claim_token)
                respond(500, {"success": 0, "fileMd5": file_md5, "error": "保存合并文件失败"})

            stat_size = file_size(final_path)
            merged_size = written_bytes if stat_size is None else stat_size

            done_written = write_atomically(os.path.join(session_dir, ".done"), json.dumps({
                "fileName": final_name, "fileSize": merged_size, "originalName": original_name,
                "totalChunks": total_chunks, "mergedAt": int(time.time()),
            }, ensure_ascii=False))
            if done_written:
                for merged_chunk in glob_files(session_dir, "*.chunk"):
                    unlink(merged_chunk)
                for aborted_chunk in glob_files(session_dir, ".*.tmp"):
                    unlink(aborted_chunk)
            unlink(os.path.join(session_dir, ".merging"))
            if not done_written:
                raise RespondError(503, {"success": 0, "fileMd5": file_md5,
                                         "error": "合并标记写入失败, 请重试", "retryAfter": 5})
            respond(200, merge_ok_result(file_md5, final_name, merged_size, "分片合并成功"))

        if method != "POST":
            respond(405, {"success": 0, "error": "分片上传仅支持 POST 请求"})

        chunk_index = to_int(params.get("chunkIndex"))
        total_chunks = to_int(params.get("totalChunks"))
        if (chunk_index is None or chunk_index < 0 or total_chunks is None
                or total_chunks < 1 or chunk_index >= total_chunks):
            respond(400, {"success": 0, "error": "chunkIndex 或 totalChunks 参数无效"})

        source_data, multipart_fields = parse_multipart(body, content_type)
        for key, value in multipart_fields.items():
            params.setdefault(key, value)
        if source_data is None:
            source_data = body
        if source_data is None:
            respond(400, {"success": 0, "error": "无法读取分片内容"})

        temp_path = os.path.join(session_dir, "." + str(chunk_index) + "." + unique_id() + ".tmp")
        try:
            with open(temp_path, "xb") as destination:
                destination.write(source_data)
        except OSError:
            unlink(temp_path)
            respond(500, {"success": 0, "error": "保存分片失败"})

        done_marker = read_merge_marker(session_dir)
        if done_marker and "totalChunks" in done_marker:
            done_final_path = os.path.join(UPLOAD_ROOT, done_marker["fileName"])
            size = file_size(done_final_path)
            if (is_file(done_final_path) and size is not None
                    and size == to_int(done_marker["fileSize"])
                    and chunk_index < to_int(done_marker["totalChunks"])):
                unlink(temp_path)
                respond(200, {
                    "success": 1, "fileMd5": file_md5, "chunkIndex": chunk_index,
                    "totalChunks": total_chunks, "ignored": True, "message": "该文件已合并, 忽略重复分片",
                })

        chunk_path = os.path.join(session_dir, str(chunk_index) + ".chunk")
        placed = False
        for _ in range(3):
            if rename(temp_path, chunk_path):
                placed = True
                break
            time.sleep(0.15)
        if not placed:
            unlink(temp_path)
            respond(200, {
                "success": 1, "fileMd5": file_md5, "chunkIndex": chunk_index,
                "totalChunks": total_chunks, "retryable": True, "error": "分片正被合并占用, 请重试",
            })
        unlink(os.path.join(session_dir, ".done"))
        respond(200, {
            "success": 1, "fileMd5": file_md5, "chunkIndex": chunk_index,
            "totalChunks": total_chunks, "message": "分片上传成功",
        })
    finally:
        if lock is not None:
            lock.release()


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        print("[upchunk] " + (fmt % args), file=sys.stderr)

    def _send(self, status, data):
        payload = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        if status == 503:
            self.send_header("Retry-After", "5")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(payload)

    def _handle(self):
        try:
            if self.command == "OPTIONS":
                self.send_response(204)
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                self.send_header("Access-Control-Allow-Headers", "Content-Type")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if self.command not in ("GET", "POST"):
                self.send_header("Allow", "GET, POST, OPTIONS")
                self._send(405, {"success": 0, "error": "仅支持 GET 和 POST 请求"})
                return

            split = urlsplit(self.path)
            query = parse_qs(split.query, keep_blank_values=True)
            length = int(self.headers.get("Content-Length") or 0)
            body = self.rfile.read(length) if length > 0 else b""
            content_type = self.headers.get("Content-Type", "")
            params = {k: v[0] for k, v in query.items()}
            if "multipart/form-data" not in content_type and body:
                try:
                    form = parse_qs(body.decode("utf-8"), keep_blank_values=True)
                    for key, value in form.items():
                        params.setdefault(key, value[0])
                except UnicodeDecodeError:
                    pass
            handle_action(self.command, params, body, content_type)
            self._send(200, {"success": 0, "error": "未知操作"})
        except RespondError as exc:
            self._send(exc.status, exc.data)
        except Exception as exc:
            print("[upchunk] error: %r" % exc, file=sys.stderr)
            self._send(500, {"success": 0, "error": "服务器内部错误"})

    do_GET = _handle
    do_POST = _handle
    do_OPTIONS = _handle
    do_PUT = _handle
    do_DELETE = _handle
    do_HEAD = _handle


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else int(os.environ.get("PORT", 8000))
    ensure_dir(CHUNKS_ROOT)
    ensure_dir(UPLOAD_ROOT)
    print("upchunk python server listening on 0.0.0.0:%d" % port)
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
