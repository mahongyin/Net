package com.drake.net.body

import com.drake.net.request.MediaConst
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import kotlin.math.min

/**
 * 分段上传请求体
 * 流式请求体，用于分段上传文件, 注意：InputStream 只能被消费一次, 重试应由调用方重新创建 body 完成,
 * 注意: Chucker 等拦截器会提前调用 writeTo 消费 InputStream, 导致真正发送时 EOF。
 * 调用方须使用不含这类拦截器的专用 OkHttpClient (见 UploadFileFragment.chunkOkHttpClient)。
 */
class ChunkStreamRequestBody(
    private val inputStream: InputStream?,
    private val fileLength: Long,// 文件总长度
    private val startOffset: Long,// 分片起始偏移量
    private val chunkSize: Long,// 分片大小
    private val mediaType: MediaType? = null,
    private val file: File? = null,
) : RequestBody() {
    init {
        require(inputStream != null || file != null) { "inputStream 和 file 不能同时为 null" }
    }

    /**
     * 返回当前分片的实际大小（最后一个分片可能小于 chunkSize）
     * 注意: 这里的contentLength 是分片大小, 不是文件大小
     */
    override fun contentLength(): Long {
        // 返回当前分片的实际大小（最后一个分片可能小于 chunkSize）
        val remaining = fileLength - startOffset
        return min(remaining, chunkSize)
    }

    override fun contentType(): MediaType? {
        return mediaType ?: MediaConst.OCTET_STREAM
    }

    /**标志 这个请求体只能写一次，请勿重复读取。
     * 这个 body 只能写一次，如果连接失败需要静默重试，不要重试我"——因为重试时同一个 InputStream 已经被消费掉了，再写就是空数据或错乱数据。
     * InputStream 只能被消费一次, 禁止 OkHttp 静默重试
     * 否则重试时流已读到一半, skip 定位失败会把数据写错; 重试应由调用方重新创建 body 完成
     *
     * skip 定位仍是从流开头顺序跳过，大 offset 时是 O(N)；这是 InputStream 的固有限制。若能拿到真实文件路径，可用 file 构造参数走 RandomAccessFile.seek 的 O(1) 路径
     */
    override fun isOneShot(): Boolean = inputStream != null //true

    override fun writeTo(sink: BufferedSink) {
        inputStream?.let { inputStream ->
            val totalBytes = contentLength()
            // InputStream.skip 不保证跳过指定字节数, 必须循环直到定位到当前分片的起始位置
            var skipped = 0L
            while (skipped < startOffset) {
                val skip = inputStream.skip(startOffset - skipped)
                if (skip <= 0) throw IOException("无法定位到分片起始位置: $startOffset")
                skipped += skip
            }
            val buffer = ByteArray(8192)
            var remaining = totalBytes
            while (remaining > 0) {
                val read = inputStream.read(buffer, 0, min(buffer.size.toLong(), remaining).toInt())
                // 不能 break: 实际写入字节必须等于 contentLength, 否则服务端会因请求体不完整而断开连接
                if (read == -1) throw IOException("分片数据不完整: 已读取 ${totalBytes - remaining} / $totalBytes 字节，检查inputStream是否被拦截器消费")
                sink.write(buffer, 0, read)
                remaining -= read
            }
        } ?: writeTo2(sink)
    }

    // 从文件中读取分片数据
    @Throws(IOException::class)
    private fun writeTo2(sink: BufferedSink) {
        file?.let { file ->
            val bytesToWrite = contentLength()
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(startOffset)
                val buffer = ByteArray(8192) // 8KB 缓冲
                var totalBytesRead: Long = 0
                var read = 0
                while (totalBytesRead < bytesToWrite && (raf.read(buffer)
                        .also { read = it }) != -1
                ) {
                    val bytesToWriteNow = min(read.toLong(), bytesToWrite - totalBytesRead).toInt()
                    sink.write(buffer, 0, bytesToWriteNow)
                    totalBytesRead += bytesToWriteNow.toLong()
                }
                if (totalBytesRead < bytesToWrite) {
                    throw IOException("分片数据不完整: 已读取 $totalBytesRead / $bytesToWrite 字节")
                }
            }
        }
    }

}