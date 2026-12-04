package com.drake.net.body

import com.drake.net.request.MediaConst
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink


/**
 * Created By Mahongyin
 * Date    2026/12/4 12:28
 *         
 */
class ChunkByteRequestBody(
    private val chunkBytes: ByteArray,// 分片大小
    private val mediaType: MediaType? = null
) : RequestBody() {

    override fun contentLength(): Long {
        // 返回当前分片的实际大小（最后一个分片可能小于 chunkSize）
        return chunkBytes.size.toLong()
    }

    override fun contentType(): MediaType? {
        return mediaType ?: MediaConst.OCTET_STREAM
    }

    //本质是"写进 okio Buffer"的进度，不是真实网络发送进度
    override fun writeTo(sink: BufferedSink) {
        val blockSize = 8192
        var offset = 0
        while (offset < chunkBytes.size) {
            val size = minOf(blockSize, chunkBytes.size - offset)
            sink.write(chunkBytes, offset, size)
            offset += size
        }
    }

//    override fun writeTo2(sink: BufferedSink) {
//        //多一层 ByteArrayInputStream 和临时 buffer 拷贝
//        // inputStream 必须只创建一次: 原写法每轮循环都新建流, 导致大分片反复写入开头 8KB
//        chunkBytes.inputStream().use { input ->
//            val buffer = ByteArray(8192) // 8KB 缓冲
//            var totalBytesRead = 0L
//            while (totalBytesRead < chunkBytes.size) {
//                val read = input.read(buffer)
//                if (read == -1) break
//                sink.write(buffer, 0, read)
//                totalBytesRead += read.toLong()
//                // 回调实时进度
//                listener.invoke(totalBytesRead)
//            }
//        }
//    }
}