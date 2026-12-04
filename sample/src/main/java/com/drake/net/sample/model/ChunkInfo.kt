package com.drake.net.sample.model

import kotlinx.serialization.Serializable


/**
 * Created By Mahongyin
 * Date    2026/12/3 00:03
 *         
 */
@Serializable
data class ChunkInfo(
    var fileMd5: String = "",
    var success: Boolean = false,
    var uploadedChunks: MutableList<Int?> = mutableListOf(),
    /** 失败时服务端返回的错误信息(index.php: {success:false, error:"..."}) */
    var error: String? = null,
    /** 该文件是否已经合并过(上次合并成功但响应丢失/用户重复选择同一文件), 可直接展示结果 */
    var merged: Boolean = false,
    var fileName: String? = null,
    var filePath: String? = null,
    var fileSize: Long = -1
)