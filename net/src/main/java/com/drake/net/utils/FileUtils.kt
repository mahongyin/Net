/*
 * MIT License
 *
 * Copyright (c) 2023 劉強東 https://github.com/liangjingkanji
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.drake.net.utils

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.drake.net.Net
import com.drake.net.tag.NetTag
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ByteString.Companion.toByteString
import okio.source
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest


/**
 * 返回文件的MD5值
 * @param base64 是否将md5值进行base64编码, 否则将返回hex编码
 */
fun File.md5(base64: Boolean = false): String? {
    try {
        val fileInputStream = FileInputStream(this)
        val digestInputStream = DigestInputStream(fileInputStream, MessageDigest.getInstance("MD5"))
        val buffer = ByteArray(1024 * 256)
        digestInputStream.use {
            while (true) if (digestInputStream.read(buffer) <= 0) break
        }
        val md5 = digestInputStream.messageDigest.digest()
        return if (base64) {
            md5.toByteString().base64()
        } else {
            md5.toByteString().hex()
        }
    } catch (e: IOException) {
        Net.debug(e)
    }
    return null
}

/**
 * 返回文件的MediaType值, 如果不存在返回null
 */
fun File.mediaType(): MediaType? {
    val fileExtension = MimeTypeMap.getFileExtensionFromUrl(absolutePath)
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(fileExtension)?.toMediaTypeOrNull()
}

/**
 * 创建File的RequestBody
 * @param contentType 如果为null则通过判断扩展名来生成MediaType
 */
fun File.toRequestBody(contentType: MediaType? = null): RequestBody {
    val fileMediaType = contentType ?: mediaType()
    return object : RequestBody() {

        override fun contentType(): MediaType? {
            return fileMediaType
        }

        override fun contentLength() = length()

        override fun writeTo(sink: BufferedSink) {
            source().use { source ->
                sink.writeAll(source)
            }
        }
    }
}

/**
 * 根据 Uri 计算文件的 MD5 值
 * @param uri 文件的 Uri (如 content:// 或 file://)
 * @return 32位小写的 MD5 字符串，失败返回 null
 */
fun Context.getFileInfoFromUri(uri: Uri): NetTag.FileInfo {
    val fileInfo = NetTag.FileInfo(uri)
    var fileSize: Long = 0
    var fileName: String? = null
    val scheme = uri.scheme
    // 1. 针对 content:// 类型的 URI，通过 ContentResolver 查询元数据
    if (ContentResolver.SCHEME_CONTENT == scheme) {
        try {
            contentResolver.query(uri, null, null, null, null).use { cursor ->
                if (cursor != null && cursor.moveToFirst()) {
                    // 获取 DISPLAY_NAME 列的索引
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1 && !cursor.isNull(nameIndex)) {
                        fileName = cursor.getString(nameIndex)
                    }
                    // 获取 SIZE 列的索引
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex != -1 && !cursor.isNull(sizeIndex)) {
                        fileSize = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (e: java.lang.Exception) {
            e.printStackTrace()
        }
    } else if (ContentResolver.SCHEME_FILE == scheme) {
        val file = File(uri.path ?:"")
        if (file.exists()) {
            fileName = file.getName()
            fileSize = file.length()
        }
    }

    // 3. 兜底策略：如果查询失败或某些特殊 URI，尝试从 URI 的最后一段路径截取
    if (fileName == null) {
        val lastSegment = uri.lastPathSegment
        // 有时最后一段可能包含特殊字符，需要清理
        if (lastSegment != null) {
            val cut = lastSegment.lastIndexOf('/')
            fileName = if (cut != -1) lastSegment.substring(cut + 1) else lastSegment
        }
    }
    if (fileSize == 0L) {
        fileSize = getFileSizeByFd(contentResolver, uri)
    }
    fileInfo.fileName = fileName
    fileInfo.fileSize = fileSize
    try {
        contentResolver.openInputStream(uri).use { inputStream ->
            if (inputStream == null) return fileInfo
            val buffer = ByteArray(8192) // 8KB 缓冲区，兼顾性能与内存
            var bytesRead: Int
            val digest = MessageDigest.getInstance("MD5")
            // 循环读取文件流，不断更新摘要
            while ((inputStream.read(buffer).also { bytesRead = it }) != -1) {
                digest.update(buffer, 0, bytesRead)
            }
            // 3. 获取最终的 MD5 字节数组并转换为十六进制字符串
            val md5Bytes = digest.digest()
            val sb = StringBuilder()
            for (b in md5Bytes) {
                // 将字节转换为两位十六进制字符
                sb.append(String.format("%02x", b))
            }
            fileInfo.fileMd5 = sb.toString()
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
    return fileInfo
}

//在某些极端情况下（例如部分云盘应用提供的 URI，或者查询 Cursor 返回的 size 不准确时），可以通过打开文件描述符来获取底层文件的大小
private fun getFileSizeByFd(resolver: ContentResolver, uri: Uri): Long {
    var fileSize: Long = 0
    var pfd: ParcelFileDescriptor? = null
    try {
        // 以只读模式打开文件描述符
        pfd = resolver.openFileDescriptor(uri, "r")
        if (pfd != null) {
            // 获取底层文件的大小
            fileSize = pfd.getStatSize()
        }
    } catch (e: java.lang.Exception) {
        e.printStackTrace()
    } finally {
        if (pfd != null) {
            try {
                pfd.close()
            } catch (e: java.lang.Exception) {
                e.printStackTrace()
            }
        }
    }
    return fileSize
}