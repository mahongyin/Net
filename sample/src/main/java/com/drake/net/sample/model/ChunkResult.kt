package com.drake.net.sample.model

import kotlinx.serialization.Serializable

/**
 * 分片上传结果
 *
 * 对应 PHP 端 upchunk/index.php 的响应:
 * 成功 `{"success":true,"fileMd5":"..","chunkIndex":0,"totalChunks":3,"message":"分片上传成功"}`
 * 失败 `{"success":false,"error":".."}` (HTTP 400/405/500)
 */
@Serializable
data class ChunkResult(
    var success: Int = 0,
    var fileMd5: String = "",
    var chunkIndex: Int = -1,
    var totalChunks: Int = -1,
    var message: String? = null,
    var error: String? = null
)
