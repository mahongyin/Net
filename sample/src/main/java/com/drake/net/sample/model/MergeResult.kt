package com.drake.net.sample.model

import kotlinx.serialization.Serializable

/**
 * 分片合并结果
 *
 * 对应 PHP 端 upchunk/index.php 的 `action=merge` 响应:
 * 成功 `{"success":true,"fileMd5":"..","fileName":"..","filePath":"uploads/..","fileSize":123}`
 * 失败 `{"success":false,"error":"..","missingChunks":[1,2]}` (HTTP 400)
 */
@Serializable
data class MergeResult(
    var success: Int = 0,
    var fileMd5: String = "",
    var fileName: String = "",
    var filePath: String = "",
    var fileSize: Long = -1,
    var message: String? = null,
    var error: String? = null,
    var missingChunks: List<Int> = emptyList()
)
