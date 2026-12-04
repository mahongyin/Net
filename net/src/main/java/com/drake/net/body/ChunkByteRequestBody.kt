package com.drake.net.body

import com.drake.net.request.MediaConst
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import kotlin.math.min


/**
 * Created By Mahongyin
 * Date    2026/12/4 12:28
 *         
 */
class ChunkByteRequestBody(
    private val chunkBytes: ByteArray,// 分片大小
    private val mediaType: MediaType? = null,
    private val listener: (currentBytes: Long) -> Unit // 进度回调接口
) : RequestBody() {

    override fun contentLength(): Long {
        // 返回当前分片的实际大小（最后一个分片可能小于 chunkSize）
        return chunkBytes.size.toLong()
    }

    override fun contentType(): MediaType? {
        return mediaType ?: MediaConst.OCTET_STREAM
    }

    override fun writeTo(sink: BufferedSink) {
        val bytesToWrite = contentLength()
        val buffer = ByteArray(8192) // 8KB 缓冲
        var totalBytesRead: Long = 0
        var read = 0
        while (totalBytesRead < bytesToWrite && (chunkBytes.inputStream().read(buffer)
                .also { read = it }) != -1
        ) {
            val bytesToWriteNow = min(read.toLong(), bytesToWrite - totalBytesRead).toInt()
            sink.write(buffer, 0, bytesToWriteNow)
            totalBytesRead += bytesToWriteNow.toLong()

            // 回调实时进度
            listener.invoke(totalBytesRead)
        }

    }
}