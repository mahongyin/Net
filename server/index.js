'use strict';

/** upchunk 分片上传服务 - Node.js 版本（等价实现 index.php） */

const http = require('http');
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const crypto = require('crypto');

const BASE_DIR = __dirname;
const CHUNKS_ROOT = path.join(BASE_DIR, 'uploads', 'chunks');
const UPLOAD_ROOT = path.join(BASE_DIR, 'uploads');

const MERGE_CLAIM_TTL = 600;
const ORPHAN_TTL = 86400;
const PRODUCT_ORPHAN_TTL = 86400;
const IDLE_TTL = 86400;
const CLAIM_HEARTBEAT = 30;
const GC_DIR_BUDGET = 500;

const MD5_RE = /^[a-fA-F0-9]{32}$/;
const LOWER_MD5_RE = /^[a-f0-9]{32}$/;
const PRODUCT_RE = /^([a-f0-9]{32})[@.][a-z0-9]{1,10}$/;
const CHUNK_INDEX_RE = /^(?:0|[1-9][0-9]*)$/;
const EXT_RE = /^[a-z0-9]{1,10}$/;
const INT_RE = /^[+-]?\d+$/;

const ALLOWED_EXT = new Set([
  'mp4', 'mkv', 'mov', 'avi', 'webm', 'flv', 'wmv', 'm4v', 'ts', '3gp',
  'mp3', 'm4a', 'aac', 'wav', 'flac', 'ogg',
  'jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'heic',
  'pdf', 'zip', '7z', 'rar', 'txt', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx',
  'apk', 'bin', 'json', 'xml', 'md', 'log', 'csv', 'tar', 'gz', 'bz2', 'xz',
]);

const MIME_EXT_MAP = {
  'video/mp4': 'mp4', 'video/x-m4v': 'm4v', 'video/x-matroska': 'mkv',
  'video/quicktime': 'mov', 'video/x-msvideo': 'avi', 'video/webm': 'webm',
  'video/ogg': 'ogg', 'video/x-flv': 'flv', 'video/x-ms-wmv': 'wmv',
  'video/x-ms-asf': 'wmv', 'video/mp2t': 'ts', 'video/3gpp': '3gp',
  'audio/3gpp': '3gp', 'audio/mpeg': 'mp3', 'audio/mp4': 'm4a',
  'audio/x-m4a': 'm4a', 'audio/aac': 'aac', 'audio/x-aac': 'aac',
  'audio/x-hx-aac-adts': 'aac', 'audio/wav': 'wav', 'audio/x-wav': 'wav',
  'audio/flac': 'flac', 'audio/x-flac': 'flac', 'audio/ogg': 'ogg',
  'image/jpeg': 'jpg', 'image/png': 'png', 'image/gif': 'gif',
  'image/webp': 'webp', 'image/bmp': 'bmp', 'image/x-ms-bmp': 'bmp',
  'image/heic': 'heic', 'image/heif': 'heic', 'application/pdf': 'pdf',
  'application/zip': 'zip', 'application/x-7z-compressed': '7z',
  'application/x-rar': 'rar', 'application/xml': 'xml', 'application/json': 'json',
  'application/vnd.rar': 'rar', 'text/plain': 'txt', 'application/msword': 'doc',
  'application/vnd.openxmlformats-officedocument.wordprocessingml.document': 'docx',
  'application/vnd.ms-excel': 'xls',
  'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet': 'xlsx',
  'application/vnd.ms-powerpoint': 'ppt',
  'application/vnd.openxmlformats-officedocument.presentationml.presentation': 'pptx',
  'application/vnd.android.package-archive': 'apk',
};

class HttpError extends Error {
  constructor(status, data) {
    super(JSON.stringify(data));
    this.status = status;
    this.data = data;
  }
}

function respond(status, data) {
  throw new HttpError(status, data);
}

function toInt(value) {
  if (typeof value === 'number' && Number.isInteger(value)) return value;
  if (typeof value === 'string' && INT_RE.test(value.trim())) {
    const n = Number(value.trim());
    return Number.isSafeInteger(n) ? n : null;
  }
  return null;
}

function uniqueId() {
  return crypto.randomBytes(12).toString('hex') + '-' + Date.now();
}

async function exists(p) {
  try { await fsp.access(p); return true; } catch (e) { return false; }
}

async function isFile(p) {
  try { return (await fsp.stat(p)).isFile(); } catch (e) { return false; }
}

async function isDir(p) {
  try { return (await fsp.stat(p)).isDirectory(); } catch (e) { return false; }
}

async function fileStat(p) {
  try { return await fsp.stat(p); } catch (e) { return null; }
}

async function ensureDir(p) {
  if (await isDir(p)) return true;
  try { await fsp.mkdir(p, { recursive: true, mode: 0o755 }); return true; }
  catch (e) { return await isDir(p); }
}

async function unlink(p) {
  try { await fsp.unlink(p); return true; } catch (e) { return false; }
}

async function rename(src, dst) {
  try { await fsp.rename(src, dst); return true; }
  catch (e) {
    try { await fsp.rename(src, dst); return true; } catch (e2) { return false; }
  }
}

async function touch(p, when) {
  try {
    const h = await fsp.open(p, 'a');
    await h.close();
    const t = when === undefined ? new Date() : new Date(when * 1000);
    await fsp.utimes(p, t, t);
    return true;
  } catch (e) { return false; }
}

async function readText(p) {
  try { return await fsp.readFile(p, 'utf8'); } catch (e) { return null; }
}

async function writeText(p, content) {
  try { await fsp.writeFile(p, content, 'utf8'); return true; }
  catch (e) { return false; }
}

async function readJson(p) {
  const raw = await readText(p);
  if (!raw) return null;
  try {
    const data = JSON.parse(raw);
    return data && typeof data === 'object' && !Array.isArray(data) ? data : null;
  } catch (e) { return null; }
}

async function globFiles(dir, pattern) {
  let names;
  try { names = await fsp.readdir(dir); } catch (e) { return []; }
  const regex = new RegExp('^' + pattern.replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*/g, '.*').replace(/\?/g, '.') + '$');
  return names.filter(n => regex.test(n)).sort();
}

async function writeAtomically(p, content) {
  const temp = p + '.' + uniqueId() + '.tmp';
  try { await fsp.writeFile(temp, content, 'utf8'); }
  catch (e) { await unlink(temp); return false; }
  if (await rename(temp, p)) return true;
  if (await unlink(p) && await rename(temp, p)) return true;
  await unlink(temp);
  return false;
}

/* 单进程内按锁文件路径串行化；多进程部署时需换成文件锁或外部互斥服务 */
const lockQueues = new Map();

async function acquireLock(p, blocking = true) {
  await touch(p);
  return new Promise(resolve => {
    let queue = lockQueues.get(p);
    if (!queue) { queue = []; lockQueues.set(p, queue); }
    const ticket = {};
    const grant = () => {
      ticket.acquired = true;
      resolve(release);
    };
    ticket.grant = grant;
    queue.push(ticket);
    if (queue.length === 1) {
      grant();
    } else if (!blocking) {
      queue.splice(queue.indexOf(ticket), 1);
      if (queue.length === 0) lockQueues.delete(p);
      resolve(null);
    }
  });

  function release() {
    const q = lockQueues.get(p);
    if (!q) return;
    q.shift();
    if (q.length > 0) q[0].grant();
    else lockQueues.delete(p);
  }
}

async function withLock(p, blocking, fn) {
  const release = await acquireLock(p, blocking);
  if (!release) return undefined;
  try { return await fn(); }
  finally { release(); }
}

async function readMergeMarker(sessionDir) {
  const p = path.join(sessionDir, '.done');
  if (!(await isFile(p))) return null;
  const data = await readJson(p);
  if (!data || !data.fileName || data.fileSize === undefined) return null;
  return data;
}

async function readMergeMarkerState(sessionDir) {
  const p = path.join(sessionDir, '.done');
  if (!(await exists(p))) return null;
  const raw = await readText(p);
  if (!raw) return false;
  const data = await readJson(p);
  if (!data || !data.fileName || data.fileSize === undefined) return false;
  return data;
}

async function readMergeClaim(sessionDir) {
  const p = path.join(sessionDir, '.merging');
  if (!(await isFile(p))) return null;
  const data = await readJson(p);
  if (!data || !data.token || data.at === undefined) return null;
  return data;
}

async function claimAge(sessionDir, claim) {
  let at = toInt(claim.at) || 0;
  const stat = await fileStat(path.join(sessionDir, '.merging'));
  if (stat && stat.mtimeMs / 1000 > at) at = stat.mtimeMs / 1000;
  const age = Date.now() / 1000 - at;
  return age > 0 ? age : 0;
}

async function releaseMergeClaim(sessionDir, token) {
  const claim = await readMergeClaim(sessionDir);
  if (claim && claim.token === token) await unlink(path.join(sessionDir, '.merging'));
}

async function abandonClaim(sessionDir, lockPath, token, totalChunks) {
  for (let i = 0; i < 5; i++) {
    const release = await acquireLock(lockPath, false);
    if (release) {
      await releaseMergeClaim(sessionDir, token);
      release();
      return;
    }
    await new Promise(r => setTimeout(r, 200));
  }
  const claimPath = path.join(sessionDir, '.merging');
  const claim = await readMergeClaim(sessionDir);
  if (claim && claim.token === token) {
    await writeText(claimPath, JSON.stringify({ token, at: 0, totalChunks }));
    await touch(claimPath, Date.now() / 1000 - MERGE_CLAIM_TTL - 1);
  }
}

function mergeOkResult(fileMd5, fileName, size, message) {
  return {
    success: 1, fileMd5, fileName, filePath: 'uploads/' + fileName,
    fileSize: size, message,
  };
}

async function waitMergedResult(sessionDir, uploadRoot, fileMd5, times = 8) {
  for (let i = 0; i < times; i++) {
    await new Promise(r => setTimeout(r, 500));
    const done = await readMergeMarker(sessionDir);
    if (done) {
      const finalPath = path.join(uploadRoot, done.fileName);
      const stat = await fileStat(finalPath);
      if (stat && stat.isFile() && stat.size === toInt(done.fileSize)) {
        return mergeOkResult(fileMd5, done.fileName, stat.size, '分片已合并, 无需重复合并');
      }
    }
    if (await readMergeClaim(sessionDir) === null) return null;
  }
  return null;
}

async function sniffMimeType(p) {
  let head = Buffer.alloc(0);
  try {
    const h = await fsp.open(p, 'r');
    head = Buffer.alloc(8192);
    const { bytesRead } = await h.read(head, 0, head.length, 0);
    await h.close();
    head = head.subarray(0, bytesRead);
  } catch (e) { return ''; }
  if (!head.length) return '';
  const hex = (s, off = 0) => head.subarray(off, off + s.length).toString('latin1') === s;
  if (hex('%PDF')) return 'application/pdf';
  if (hex('PK\x03\x04') || hex('PK\x05\x06')) return 'application/zip';
  if (hex('\xff\xd8\xff')) return 'image/jpeg';
  if (hex('\x89PNG\r\n\x1a\n')) return 'image/png';
  if (hex('GIF87a') || hex('GIF89a')) return 'image/gif';
  if (head.length >= 12 && hex('RIFF') && hex('WEBP', 8)) return 'image/webp';
  if (hex('BM')) return 'image/bmp';
  if (head.length >= 12 && hex('ftyp', 4)) {
    const brand = head.subarray(8, 12).toString('latin1');
    if (brand === 'M4A ' || brand === 'mp4a') return 'audio/mp4';
    return 'video/mp4';
  }
  if (hex('\x1a\x45\xdf\xa3')) return 'video/x-matroska';
  if (hex('OggS')) return 'audio/ogg';
  if (hex('fLaC')) return 'audio/flac';
  if (hex('ID3') || (head.length >= 2 && head[0] === 0xff && (head[1] & 0xe0) === 0xe0)) return 'audio/mpeg';
  if (hex('Rar!')) return 'application/vnd.rar';
  if (hex('7z\xbc\xaf\x27\x1c')) return 'application/x-7z-compressed';
  if (head.subarray(0, 5).toString('latin1') === '<?xml') return 'application/xml';
  try {
    const sample = head.subarray(0, 512).toString('utf8');
    if (sample && [...sample].every(ch => ch >= ' ' || ch === '\r' || ch === '\n' || ch === '\t')) {
      return 'text/plain';
    }
  } catch (e) { /* ignore */ }
  return '';
}

async function sniffOoxmlExt(p) {
  try {
    const h = await fsp.open(p, 'r');
    const stat = await h.stat();
    const tailLen = Math.min(stat.size, 65557);
    const tail = Buffer.alloc(tailLen);
    await h.read(tail, 0, tailLen, stat.size - tailLen);
    let eocd = -1;
    for (let i = tail.length - 22; i >= 0; i--) {
      if (tail.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
    }
    if (eocd < 0) { await h.close(); return ''; }
    const count = tail.readUInt16LE(eocd + 10);
    const cdOffset = tail.readUInt32LE(eocd + 16);
    const cdSize = tail.readUInt32LE(eocd + 12);
    if (count === 0 || count > 5000 || cdSize > 32 * 1024 * 1024) { await h.close(); return ''; }
    const cd = Buffer.alloc(cdSize);
    await h.read(cd, 0, cdSize, cdOffset);
    await h.close();
    const names = new Set();
    let pos = 0;
    for (let i = 0; i < count; i++) {
      if (pos + 46 > cd.length || cd.readUInt32LE(pos) !== 0x02014b50) return '';
      const nameLen = cd.readUInt16LE(pos + 28);
      const extraLen = cd.readUInt16LE(pos + 30);
      const commentLen = cd.readUInt16LE(pos + 32);
      names.add(cd.toString('utf8', pos + 46, pos + 46 + nameLen));
      pos += 46 + nameLen + extraLen + commentLen;
    }
    if (!names.has('[Content_Types].xml')) return '';
    if (names.has('word/document.xml')) return 'docx';
    if (names.has('xl/workbook.xml')) return 'xlsx';
    if (names.has('ppt/presentation.xml')) return 'pptx';
    return '';
  } catch (e) { return ''; }
}

async function buildMergedFileName(fileMd5, originalName, probePath) {
  let ext = '';
  if (typeof originalName === 'string' && originalName !== '') {
    const base = originalName.replace(/[. \t]+$/, '');
    const dot = base.lastIndexOf('.');
    if (dot >= 0 && dot < base.length - 1) ext = base.slice(dot + 1).toLowerCase();
    if (!EXT_RE.test(ext)) ext = '';
  }
  if (!ALLOWED_EXT.has(ext)) {
    ext = '';
    if (probePath && await isFile(probePath)) {
      const mime = await sniffMimeType(probePath);
      if (!mime) {
        console.error('upchunk: mime sniff failed, ext fallback to bin: ' + probePath);
      } else if (MIME_EXT_MAP[mime]) {
        ext = MIME_EXT_MAP[mime];
        if (mime === 'application/zip') {
          const ooxml = await sniffOoxmlExt(probePath);
          if (ooxml) ext = ooxml;
        }
      }
    }
    if (!ALLOWED_EXT.has(ext)) ext = 'bin';
  }
  return fileMd5 + '.' + ext;
}

async function runGc(chunksRoot, uploadRoot, force = false) {
  const throttlePath = path.join(chunksRoot, '.gc');
  if (!force) {
    const stat = await fileStat(throttlePath);
    if (stat && stat.mtimeMs / 1000 > Date.now() / 1000 - 3600) return;
  }
  if (!await ensureDir(chunksRoot)) return;
  await touch(throttlePath);

  const now = Date.now() / 1000;
  const trashRoot = path.join(chunksRoot, '.trash');
  if (!await ensureDir(trashRoot)) return;

  for (const staleDir of await globFiles(trashRoot, '*')) {
    const full = path.join(trashRoot, staleDir);
    if (!await isDir(full)) continue;
    const stat = await fileStat(full);
    if (!stat || stat.mtimeMs / 1000 > now - 3600) continue;
    for (const staleFile of await globFiles(full, '.*')) {
      const fp = path.join(full, staleFile);
      if (await isFile(fp)) await unlink(fp);
    }
    try { await fsp.rmdir(full); } catch (e) { /* ignore */ }
  }

  for (const name of await globFiles(uploadRoot, '.*.merge')) {
    const p = path.join(uploadRoot, name);
    const stat = await fileStat(p);
    if (stat && stat.mtimeMs / 1000 < now - ORPHAN_TTL) await unlink(p);
  }

  const productNames = (await globFiles(uploadRoot, '*')).filter(n => PRODUCT_RE.test(n));
  productNames.sort();
  const productTotal = productNames.length;
  const productCursorPath = path.join(chunksRoot, '.gc-file-cursor');
  let productStart = 0;
  const productCursor = (await readText(productCursorPath) || '').trim();
  if (productTotal > 0 && productCursor) {
    const idx = productNames.indexOf(productCursor);
    if (idx >= 0) productStart = (idx + 1) % productTotal;
  }
  let fileBudget = GC_DIR_BUDGET;
  for (let order = 0; order < productTotal; order++) {
    if (fileBudget-- <= 0) break;
    const productName = productNames[(order + productStart) % productTotal];
    await writeText(productCursorPath, productName);
    const matched = PRODUCT_RE.exec(productName);
    if (!matched) continue;
    const productPath = path.join(uploadRoot, productName);
    let stat = await fileStat(productPath);
    if (!stat || stat.mtimeMs / 1000 > now - PRODUCT_ORPHAN_TTL) continue;
    const productSessionDir = path.join(chunksRoot, matched[1]);
    if (!await isDir(productSessionDir)) continue;
    const lockPath = path.join(productSessionDir, '.lock');
    await withLock(lockPath, false, async () => {
      const claim = await readMergeClaim(productSessionDir);
      const merging = claim && await claimAge(productSessionDir, claim) < MERGE_CLAIM_TTL;
      const doneState = await readMergeMarkerState(productSessionDir);
      const referenced = doneState && typeof doneState === 'object' && doneState.fileName === productName;
      let replaced = false;
      if (doneState && typeof doneState === 'object' && !referenced) {
        const replacedPath = path.join(uploadRoot, doneState.fileName);
        const replacedStat = await fileStat(replacedPath);
        replaced = replacedStat && replacedStat.isFile() && replacedStat.size === toInt(doneState.fileSize);
      }
      stat = await fileStat(productPath);
      const removable = !merging && !referenced
        && (doneState === null || replaced)
        && stat && stat.mtimeMs / 1000 <= now - PRODUCT_ORPHAN_TTL;
      if (removable) await unlink(productPath);
    });
  }

  const sessionNames = (await globFiles(chunksRoot, '*')).filter(n => LOWER_MD5_RE.test(n));
  const sessionTotal = sessionNames.length;
  const sessionCursorPath = path.join(chunksRoot, '.gc-cursor');
  let sessionStart = 0;
  const sessionCursor = (await readText(sessionCursorPath) || '').trim();
  if (sessionTotal > 0 && sessionCursor) {
    const idx = sessionNames.indexOf(sessionCursor);
    if (idx >= 0) sessionStart = (idx + 1) % sessionTotal;
  }
  let budget = GC_DIR_BUDGET;
  for (let order = 0; order < sessionTotal; order++) {
    if (budget-- <= 0) break;
    const sessionName = sessionNames[(order + sessionStart) % sessionTotal];
    await writeText(sessionCursorPath, sessionName);
    const sessionDir = path.join(chunksRoot, sessionName);
    if (!await isDir(sessionDir)) continue;
    const lockPath = path.join(sessionDir, '.lock');
    const removable = await withLock(lockPath, false, async () => {
      const claim = await readMergeClaim(sessionDir);
      if (claim && await claimAge(sessionDir, claim) < MERGE_CLAIM_TTL) {
        for (const tmp of await globFiles(sessionDir, '.*.tmp')) {
          const st = await fileStat(path.join(sessionDir, tmp));
          if (st && st.mtimeMs / 1000 < now - ORPHAN_TTL) await unlink(path.join(sessionDir, tmp));
        }
        return false;
      }
      if (claim) await unlink(path.join(sessionDir, '.merging'));
      for (const tmp of await globFiles(sessionDir, '.*.tmp')) {
        const st = await fileStat(path.join(sessionDir, tmp));
        if (st && st.mtimeMs / 1000 < now - ORPHAN_TTL) await unlink(path.join(sessionDir, tmp));
      }
      const doneState = await readMergeMarkerState(sessionDir);
      if (doneState === false) return false;
      if (doneState && typeof doneState === 'object') {
        const finalPath = path.join(uploadRoot, doneState.fileName);
        const st = await fileStat(finalPath);
        if (!st || !st.isFile() || st.size !== toInt(doneState.fileSize)) return false;
        return false;
      }
      const hasData = (await globFiles(sessionDir, '*.chunk')).length > 0
        || (await globFiles(sessionDir, '.*.tmp')).length > 0;
      const st = await fileStat(sessionDir);
      const idle = st && st.mtimeMs / 1000 <= now - IDLE_TTL;
      return !hasData && !!idle;
    });
    if (!removable) continue;

    const trashPath = path.join(trashRoot, sessionName + '-' + uniqueId());
    if (!await rename(sessionDir, trashPath)) continue;
    if ((await globFiles(trashPath, '*.chunk')).length > 0
        || (await globFiles(trashPath, '.*.tmp')).length > 0) {
      await rename(trashPath, sessionDir);
      continue;
    }
    await unlink(path.join(trashPath, '.lock'));
    try { await fsp.rmdir(trashPath); } catch (e) { /* ignore */ }
  }
}

function parseMultipart(body, contentType) {
  const result = { file: null, fields: {} };
  if (!body || !body.length) return result;
  const m = /boundary=(?:"([^"]+)"|([^;]+))/i.exec(contentType || '');
  if (!m) return result;
  const boundary = Buffer.from('--' + (m[1] || m[2]).trim());
  let start = body.indexOf(boundary);
  while (start >= 0) {
    const headStart = start + boundary.length;
    const next = body.indexOf(boundary, headStart);
    if (next < 0) break;
    let part = body.subarray(headStart, next);
    if (part.subarray(0, 2).toString('latin1') === '\r\n') part = part.subarray(2);
    if (part.subarray(-2).toString('latin1') === '\r\n') part = part.subarray(0, part.length - 2);
    const sep = part.indexOf('\r\n\r\n');
    if (sep >= 0) {
      const head = part.subarray(0, sep).toString('latin1');
      const data = part.subarray(sep + 4);
      const nameMatch = /name="([^"]+)"/i.exec(head);
      if (nameMatch) {
        if (/name="file"(?:;|\r|$)/i.test(head)) result.file = data;
        else result.fields[nameMatch[1]] = data.toString('utf8');
      }
    }
    start = next;
  }
  return result;
}

async function handleRequest(method, params, body, contentType) {
  const action = params.action;
  let fileMd5 = params.fileMd5;

  if (action === 'gc') {
    await runGc(CHUNKS_ROOT, UPLOAD_ROOT, true);
    respond(200, { success: 1, message: '垃圾回收完成' });
  }

  if (typeof fileMd5 !== 'string' || !MD5_RE.test(fileMd5)) {
    respond(400, { success: 0, error: 'fileMd5 必须是 32 位十六进制字符串' });
  }
  fileMd5 = fileMd5.toLowerCase();

  await runGc(CHUNKS_ROOT, UPLOAD_ROOT, false);

  const sessionDir = path.join(CHUNKS_ROOT, fileMd5);
  if (!await ensureDir(sessionDir)) {
    respond(500, { success: 0, error: '无法创建分片存储目录' });
  }
  const lockPath = path.join(sessionDir, '.lock');

  if (action === 'check') {
    return withLock(lockPath, true, () => checkChunks(fileMd5, sessionDir));
  }

  if (action === 'merge') {
    const merged = await mergeChunks(method, params, fileMd5, sessionDir, lockPath);
    return merged;
  }

  return withLock(lockPath, true,
    () => uploadChunk(method, params, fileMd5, sessionDir, lockPath, body, contentType));
}

async function checkChunks(fileMd5, sessionDir) {
  const uploaded = [];
  for (const name of await globFiles(sessionDir, '*.chunk')) {
    const idx = name.slice(0, -6);
    if (CHUNK_INDEX_RE.test(idx)) uploaded.push(parseInt(idx, 10));
  }
  uploaded.sort((a, b) => a - b);

  const done = await readMergeMarker(sessionDir);
  if (done) {
    const finalPath = path.join(UPLOAD_ROOT, done.fileName);
    const st = await fileStat(finalPath);
    if (st && st.isFile() && st.size === toInt(done.fileSize)) {
      respond(200, {
        success: 1, fileMd5, uploadedChunks: uploaded, merged: true,
        fileName: done.fileName, filePath: 'uploads/' + done.fileName, fileSize: st.size,
      });
    }
  }
  respond(200, { success: 1, fileMd5, uploadedChunks: uploaded, merged: false });
}

async function mergeChunks(method, params, fileMd5, sessionDir, lockPath) {
  if (method !== 'POST') respond(405, { success: 0, error: '分片合并仅支持 POST 请求' });
  const totalChunks = toInt(params.totalChunks);
  if (totalChunks === null || totalChunks < 1) {
    respond(400, { success: 0, error: 'totalChunks 参数无效' });
  }
  const maxTotalChunks = 20000;
  if (totalChunks > maxTotalChunks) {
    respond(400, { success: 0, error: 'totalChunks 超出上限 ' + maxTotalChunks });
  }
  const originalName = typeof params.fileName === 'string'
    ? path.basename(params.fileName.replace(/\\/g, '/')) : '';
  const expectedSize = toInt(params.fileSize);

  if (!await ensureDir(UPLOAD_ROOT)) {
    respond(500, { success: 0, error: '无法创建上传目录' });
  }

  const done = await readMergeMarker(sessionDir);
  if (done) {
    const finalPath = path.join(UPLOAD_ROOT, done.fileName);
    const st = await fileStat(finalPath);
    if (st && st.isFile() && st.size === toInt(done.fileSize)) {
      respond(200, mergeOkResult(fileMd5, done.fileName, st.size, '分片已合并, 无需重复合并'));
    }
  }

  let claimToken = null;
  let chunkSizes = new Map();
  let waitForMerge = false;
  await withLock(lockPath, true, async () => {
    const claim = await readMergeClaim(sessionDir);
    if (claim && await claimAge(sessionDir, claim) < MERGE_CLAIM_TTL) {
      waitForMerge = true;
      return;
    }

    chunkSizes = new Map();
    const missingChunks = [];
    for (let i = 0; i < totalChunks; i++) {
      const st = await fileStat(path.join(sessionDir, i + '.chunk'));
      if (!st || !st.isFile() || st.size <= 0) {
        if (missingChunks.length < 100) missingChunks.push(i);
        continue;
      }
      chunkSizes.set(i, st.size);
    }
    if (missingChunks.length > 0) {
      if (claim) await unlink(path.join(sessionDir, '.merging'));
      respond(200, {
        success: 0, fileMd5,
        error: '分片不完整, 缺少 ' + missingChunks.length + ' 个分片',
        missingChunks,
      });
    }
    let snapshotBytes = 0;
    for (const size of chunkSizes.values()) snapshotBytes += size;
    if (expectedSize !== null && snapshotBytes !== expectedSize) {
      if (claim) await unlink(path.join(sessionDir, '.merging'));
      respond(200, {
        success: 0, fileMd5,
        error: '分片总大小与客户端声明不一致: 期望 ' + expectedSize + ', 实际 ' + snapshotBytes,
      });
    }
    claimToken = fileMd5 + '-' + uniqueId();
    await writeAtomically(path.join(sessionDir, '.merging'), JSON.stringify({
      token: claimToken, at: Math.floor(Date.now() / 1000), totalChunks,
    }));
  });

  if (waitForMerge) {
    const merged = await waitMergedResult(sessionDir, UPLOAD_ROOT, fileMd5);
    if (merged !== null) respond(200, merged);
    throw new HttpError(503, {
      success: 0, fileMd5, error: '该文件正在合并中, 请稍后重试',
    });
  }

  return commitMerge(fileMd5, sessionDir, lockPath, totalChunks, originalName,
    expectedSize, claimToken, chunkSizes);
}

async function commitMerge(fileMd5, sessionDir, lockPath, totalChunks,
                            originalName, expectedSize, claimToken, chunkSizes) {
  const claimPath = path.join(sessionDir, '.merging');
  const tempFinalPath = path.join(UPLOAD_ROOT, '.' + uniqueId() + '.merge');
  let writtenBytes = 0;
  let copyError = null;
  let finalHandle = null;
  try {
    finalHandle = await fsp.open(tempFinalPath, 'wx');
    const sorted = [...chunkSizes.entries()].sort((a, b) => a[0] - b[0]);
    let lastBeat = Date.now();
    for (const [chunkIndex, chunkSize] of sorted) {
      const chunkPath = path.join(sessionDir, chunkIndex + '.chunk');
      let data;
      try { data = await fsp.readFile(chunkPath); }
      catch (e) { copyError = '读取分片 ' + chunkIndex + ' 失败, 请重试'; break; }
      await finalHandle.write(data, 0, data.length, writtenBytes);
      if (data.length !== chunkSize) {
        copyError = '分片 ' + chunkIndex + ' 在合并过程中被修改, 请重试';
        break;
      }
      writtenBytes += data.length;
      if (Date.now() - lastBeat >= CLAIM_HEARTBEAT * 1000) {
        const beatClaim = await readMergeClaim(sessionDir);
        if (!beatClaim || beatClaim.token !== claimToken) {
          copyError = '合并声明已被回收, 请重试';
          break;
        }
        await touch(claimPath);
        lastBeat = Date.now();
      }
    }
  } catch (e) {
    copyError = copyError || '无法创建合并文件';
  } finally {
    if (finalHandle) await finalHandle.close();
  }

  if (copyError) {
    await unlink(tempFinalPath);
    await abandonClaim(sessionDir, lockPath, claimToken, totalChunks);
    respond(500, { success: 0, fileMd5, error: copyError });
  }

  return withLock(lockPath, true, async () => {
    const claim = await readMergeClaim(sessionDir);
    if (!claim || claim.token !== claimToken) {
      await unlink(tempFinalPath);
      throw new HttpError(503, { success: 0, fileMd5, error: '合并期间状态已变化, 请重试' });
    }
    const done = await readMergeMarker(sessionDir);
    if (done) {
      const finalPath = path.join(UPLOAD_ROOT, done.fileName);
      const st = await fileStat(finalPath);
      if (st && st.isFile() && st.size === toInt(done.fileSize)) {
        await unlink(tempFinalPath);
        await releaseMergeClaim(sessionDir, claimToken);
        return mergeOkResult(fileMd5, done.fileName, st.size, '分片已合并, 无需重复合并');
      }
    }
    if (writtenBytes <= 0) {
      await unlink(tempFinalPath);
      await releaseMergeClaim(sessionDir, claimToken);
      respond(200, { success: 0, fileMd5, error: '合并结果为空' });
    }
    if (expectedSize !== null && writtenBytes !== expectedSize) {
      await unlink(tempFinalPath);
      await releaseMergeClaim(sessionDir, claimToken);
      respond(200, {
        success: 0, fileMd5,
        error: '合并后大小与客户端声明不一致: 期望 ' + expectedSize + ', 实际 ' + writtenBytes,
      });
    }

    const finalName = await buildMergedFileName(fileMd5, originalName, tempFinalPath);
    const finalPath = path.join(UPLOAD_ROOT, finalName);
    let committed = await rename(tempFinalPath, finalPath);
    if (!committed && await isFile(finalPath)) {
      await unlink(finalPath);
      committed = await rename(tempFinalPath, finalPath);
    }
    if (!committed) {
      await releaseMergeClaim(sessionDir, claimToken);
      respond(500, { success: 0, fileMd5, error: '保存合并文件失败' });
    }
    const st = await fileStat(finalPath);
    const mergedSize = st ? st.size : writtenBytes;
    const doneWritten = await writeAtomically(path.join(sessionDir, '.done'), JSON.stringify({
      fileName: finalName, fileSize: mergedSize, originalName,
      totalChunks, mergedAt: Math.floor(Date.now() / 1000),
    }));
    if (doneWritten) {
      for (const name of await globFiles(sessionDir, '*.chunk')) await unlink(path.join(sessionDir, name));
      for (const name of await globFiles(sessionDir, '.*.tmp')) await unlink(path.join(sessionDir, name));
    }
    await unlink(path.join(sessionDir, '.merging'));
    if (!doneWritten) {
      throw new HttpError(503, { success: 0, fileMd5, error: '合并标记写入失败, 请重试' });
    }
    return mergeOkResult(fileMd5, finalName, mergedSize, '分片合并成功');
  });
}

async function uploadChunk(method, params, fileMd5, sessionDir, lockPath, body, contentType) {
  if (method !== 'POST') respond(405, { success: 0, error: '分片上传仅支持 POST 请求' });
  const chunkIndex = toInt(params.chunkIndex);
  const totalChunks = toInt(params.totalChunks);
  if (chunkIndex === null || chunkIndex < 0 || totalChunks === null
      || totalChunks < 1 || chunkIndex >= totalChunks) {
    respond(400, { success: 0, error: 'chunkIndex 或 totalChunks 参数无效' });
  }
  const source = parseMultipart(body, contentType).file || body || Buffer.alloc(0);
  const tempPath = path.join(sessionDir, '.' + chunkIndex + '.' + uniqueId() + '.tmp');
  try {
    await fsp.writeFile(tempPath, source, { flag: 'wx' });
  } catch (e) {
    await unlink(tempPath);
    respond(500, { success: 0, error: '保存分片失败' });
  }

  const done = await readMergeMarker(sessionDir);
  if (done && done.totalChunks !== undefined) {
    const finalPath = path.join(UPLOAD_ROOT, done.fileName);
    const st = await fileStat(finalPath);
    if (st && st.isFile() && st.size === toInt(done.fileSize)
        && chunkIndex < toInt(done.totalChunks)) {
      await unlink(tempPath);
      respond(200, {
        success: 1, fileMd5, chunkIndex, totalChunks,
        ignored: true, message: '该文件已合并, 忽略重复分片',
      });
    }
  }

  const chunkPath = path.join(sessionDir, chunkIndex + '.chunk');
  let placed = false;
  for (let i = 0; i < 3 && !placed; i++) {
    placed = await rename(tempPath, chunkPath);
    if (!placed) await new Promise(r => setTimeout(r, 150));
  }
  if (!placed) {
    await unlink(tempPath);
    respond(200, {
      success: 1, fileMd5, chunkIndex, totalChunks,
      retryable: true, error: '分片正被合并占用, 请重试',
    });
  }
  await unlink(path.join(sessionDir, '.done'));
  respond(200, {
    success: 1, fileMd5, chunkIndex, totalChunks, message: '分片上传成功',
  });
}

function send(res, status, data, retryAfter = false) {
  const payload = Buffer.from(JSON.stringify(data), 'utf8');
  res.writeHead(status, {
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type',
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': payload.length,
    ...(retryAfter ? { 'Retry-After': '5' } : {}),
  });
  res.end(payload);
}

const server = http.createServer(async (req, res) => {
  if (req.method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type',
      'Content-Length': 0,
    });
    res.end();
    return;
  }
  if (req.method !== 'GET' && req.method !== 'POST') {
    res.setHeader('Allow', 'GET, POST, OPTIONS');
    send(res, 405, { success: 0, error: '仅支持 GET 和 POST 请求' });
    return;
  }

  const chunks = [];
  let length = 0;
  try {
    for await (const chunk of req) {
      chunks.push(chunk);
      length += chunk.length;
    }
  } catch (e) {
    send(res, 400, { success: 0, error: '读取请求体失败' });
    return;
  }
  const body = Buffer.concat(chunks, length);
  const contentType = req.headers['content-type'] || '';
  const url = new URL(req.url, 'http://localhost');
  const params = {};
  for (const [k, v] of url.searchParams.entries()) params[k] = v;
  if (contentType.includes('multipart/form-data') && body.length) {
    for (const [k, v] of Object.entries(parseMultipart(body, contentType).fields)) {
      if (!(k in params)) params[k] = v;
    }
  } else if (body.length) {
    const form = new URLSearchParams(body.toString('utf8'));
    for (const [k, v] of form.entries()) {
      if (!(k in params)) params[k] = v;
    }
  }

  try {
    const result = await handleRequest(req.method, params, body, contentType);
    send(res, 200, result || { success: 0, error: '未知操作' });
  } catch (e) {
    if (e instanceof HttpError) {
      send(res, e.status, e.data, e.status === 503);
    } else {
      console.error('[upchunk] error:', e);
      send(res, 500, { success: 0, error: '服务器内部错误' });
    }
  }
});

(async () => {
  await ensureDir(CHUNKS_ROOT);
  await ensureDir(UPLOAD_ROOT);
  const port = Number(process.env.PORT || process.argv[2] || 8000);
  server.listen(port, '0.0.0.0', () => {
    console.log('upchunk node server listening on 0.0.0.0:' + port);
  });
})();
