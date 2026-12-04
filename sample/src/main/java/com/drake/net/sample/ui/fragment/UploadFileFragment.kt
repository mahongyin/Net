package com.drake.net.sample.ui.fragment

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import com.drake.engine.base.EngineFragment
import com.drake.net.Get
import com.drake.net.Post
import com.drake.net.body.ChunkByteRequestBody
import com.drake.net.body.ChunkStreamRequestBody
import com.drake.net.component.Progress
import com.drake.net.exception.RequestParamsException
import com.drake.net.interfaces.ProgressListener
import com.drake.net.sample.R
import com.drake.net.sample.constants.Api
import com.drake.net.sample.contract.AlbumSelectContract
import com.drake.net.sample.contract.VideoSelectContract
import com.drake.net.sample.converter.SerializationConverter
import com.drake.net.sample.databinding.FragmentUploadFileBinding
import com.drake.net.sample.model.ChunkInfo
import com.drake.net.sample.model.ChunkResult
import com.drake.net.sample.model.MergeResult
import com.drake.net.sample.utils.RandomFileUtils
import com.drake.net.utils.TipUtils
import com.drake.net.utils.getFileInfoFromUri
import com.drake.net.utils.scopeNetLife
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil


class UploadFileFragment : EngineFragment<FragmentUploadFileBinding>(R.layout.fragment_upload_file) {

    /**
     * 单飞守卫
     *
     * 连续点击/重复选同一个文件会起两条上传流程: 先完成的那条会合并成功并删掉服务端分片,
     * 后一条再合并就只会报"分片不完整"; 同时两条进度回调会互相抢 UI
     */
    private val uploading = AtomicBoolean(false)

    private val albumSelectLauncher = registerForActivityResult(AlbumSelectContract()) {
        when (it.code) {
            Activity.RESULT_CANCELED -> TipUtils.toast("取消图片选择")
            Activity.RESULT_OK -> uploadUri(it.uri)
        }
    }
    private val videoSelectLauncher = registerForActivityResult(VideoSelectContract()) {
        when (it.code) {
            Activity.RESULT_CANCELED -> TipUtils.toast("取消视频选择")
            // 分片上传是耗时操作, 必须在协程中执行, 否则会阻塞 ActivityResult 回调所在的主线程导致 ANR
            Activity.RESULT_OK -> scopeNetLife {
                if (!uploading.compareAndSet(false, true)) {
                    TipUtils.toast("已有分片上传任务在进行, 请等待完成")
                    return@scopeNetLife
                }
                try {
                    uploadChunkFile(requireContext(), it.uri!!)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // e.message 可能为 null(EOFException / ConnectionShutdownException / 明文 HTTP 被拒时的包装异常),
                    // 只打印 message 会得到 "分片上传失败: null", 连异常类型都没有, 根本无法定位
                    Log.e(TAG, "分片上传失败", e)
                    val reason = e.message?.takeIf { it.isNotBlank() }
                        ?: e.cause?.message?.takeIf { it.isNotBlank() }
                        ?: e.javaClass.name
                    TipUtils.toast("分片上传失败: $reason")
                } finally {
                    uploading.set(false)
                }
            }
        }
    }

    override fun initView() {
        binding.btnFile.setOnClickListener {
            uploadFile()
        }
        binding.btnUri.setOnClickListener {
            albumSelectLauncher.launch(null)
        }
        binding.btnChunkFile.setOnClickListener {
            videoSelectLauncher.launch(null)
        }
    }

    /**
     * 预检: 获取服务端已接收的分片索引, 用于断点续传
     *
     * index.php: `GET ?action=check&fileMd5=<32位hex>`
     * → `{success, fileMd5, uploadedChunks:[Int], merged, fileName, filePath, fileSize}`
     *
     * `merged=true` 表示该文件之前已经合并完成(例如上次合并成功但响应丢失), 客户端无需再传
     */
    private suspend fun precheckFromServer(fileMd5: String): ChunkInfo = coroutineScope {
        val info = try {
            Get<ChunkInfo>(SERVER_URL) {
                param("action", "check")
                param("fileMd5", fileMd5)
            }.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RequestParamsException) {
            // 4xx 时转换器直接抛异常且没消费响应体, 借这里把服务端的 error 文案带出来,
            // 否则用户只能看到 "分片上传失败: 400", 完全不知道是 fileMd5 格式问题
            throw IOException(readServerError(e, "预检请求被服务端拒绝(HTTP ${e.response.code})"), e)
        }
        if (!info.success) throw IOException("服务端预检失败: ${info.error}")
        info
    }

    /**
     * 通知服务端合并分片
     *
     * index.php: `POST action=merge&fileMd5=&totalChunks=&fileName=&fileSize=`
     * → `{success, fileName, filePath, fileSize}`;
     * 缺片/大小不符属于业务失败, 服务端返回 `200 + success=false`, 这样才能拿到 error/missingChunks 结构化字段
     *
     * 合并耗时随文件变大, 不能沿用全局 30s 读超时; 服务端用 .done 标记做了幂等,
     * 因此网络类失败(含服务端 503 "该文件正在合并中")可以安全退避重试, 而业务失败(缺片/大小不符)重试无意义
     */
    private suspend fun mergeFileOnServer(
        fileMd5: String,
        totalChunks: Int,
        filename: String,
        fileSize: Long
    ): Unit = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        repeat(MAX_CHUNK_RETRY) { attempt ->
            val result = try {
                Post<MergeResult>(SERVER_URL) {
                    // 服务端合并期间不返回任何字节, 全局 30s readTimeout 会把大文件合并误判为超时
                    setClient { readTimeout(MERGE_READ_TIMEOUT, TimeUnit.SECONDS) }
                    param("action", "merge")
                    param("fileMd5", fileMd5)
                    param("totalChunks", totalChunks.toString())
                    param("fileName", filename)
                    param("fileSize", fileSize.toString())
                }.await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RequestParamsException) {
                // 4xx 是参数/状态错误, 重试不会变好(并发冲突服务端返回的是 503, 会走下面的通用重试)
                throw IOException(readServerError(e, "合并请求被服务端拒绝(HTTP ${e.response.code})"), e)
            } catch (e: Exception) {
                lastError = e
                // 服务端发现另一个请求正在合并时会先等 4s 再返回 503, 用 RETRY_INTERVAL 会让重试过早打回去
                if (attempt < MAX_CHUNK_RETRY - 1) delay(MERGE_RETRY_INTERVAL * (attempt + 1))
                null
            }

            if (result != null) {
                if (result.success!=1) throw IOException(result.error ?: "服务端合并失败")
                // 结果校验: 合并后的文件大小必须与本地文件一致
                if (result.fileSize != fileSize) {
                    throw IOException("合并后文件大小不一致: 本地 $fileSize, 服务端 ${result.fileSize}")
                }
                showMergeResult(result.filePath, result.fileSize)
                return@withContext
            }
        }
        throw lastError ?: IOException("服务端合并失败")
    }

    /**
     * 解析 4xx 响应体里的服务端 error 文案
     *
     * 转换器在 400..499 直接抛异常且没有消费响应体, 所以这里还能读出来.
     * 用 JsonObject 而不是具体模型, 同一份逻辑才能同时服务 check 和 merge
     */
    private fun readServerError(e: RequestParamsException, fallback: String): String {
        val body = runCatching { e.response.body?.string() }.getOrNull()
        val message = body?.let { text ->
            runCatching {
                val json = SerializationConverter.jsonDecoder.decodeFromString(JsonObject.serializer(), text)
                (json["error"] as? JsonPrimitive)?.contentOrNull
            }.getOrNull()
        }
        return message?.takeIf { it.isNotBlank() } ?: fallback
    }

    /** 合并完成后的 UI 展示 */
    private fun showMergeResult(filePath: String, fileSize: Long) {
        binding.seek.post {
            if (!isAdded) return@post
            binding.seek.progress = 100
            binding.tvProgress.text = buildString {
                append("分片合并完成: 100%")
                append("\n\n文件路径: $filePath")
                append("\n\n文件大小: ${Formatter.formatFileSize(requireContext(), fileSize)}")
            }
        }
    }

    /**
     * 分片上传
     *
     * 整个流程必须在协程中执行: 阻塞等待(如 CountDownLatch.await)主线程会直接导致 ANR
     */
    private suspend fun uploadChunkFile(context: Context, fileUri: Uri) {
        // 读取文件信息包含计算整个文件的 MD5, 是耗时 IO, 不能放在主线程
        val fileInfo = withContext(Dispatchers.IO) { context.getFileInfoFromUri(fileUri) }
        val fileMd5: String = fileInfo.fileMd5
        val fileSize: Long = fileInfo.fileSize
        // 服务端要求 fileMd5 为 32 位十六进制, 不满足直接返回避免无谓的 400
        if (!MD5_REGEX.matches(fileMd5)) {
            TipUtils.toast("文件 MD5 计算失败, 无法上传: '$fileMd5'")
            return
        }
        // file 字段必须带文件名: 没有 filename 的 part 不会进入 PHP 的 $_FILES, 服务端会返回"接收分片文件失败"
        val filename: String = fileInfo.fileName ?: "chunk_${fileMd5.take(8)}.bin"
        val totalChunks = ceil(fileSize.toDouble() / CHUNK_SIZE).toInt()
        if (totalChunks <= 0) {
            TipUtils.toast("文件为空, 无法上传")
            return
        }

        // 1. 预检: 已合并过就直接展示结果(例如上次合并成功但响应丢失), 否则拿到已上传分片做续传
        val precheck = precheckFromServer(fileMd5)
        if (precheck.merged) {
            // 服务端说已合并, 但路径或大小缺失说明 .done 与成品已不一致:
            // 宁可报错让用户重传, 也不能展示 uploads/null 或 -1 字节这种假结果
            val mergedPath = precheck.filePath
                ?: precheck.fileName?.takeIf { it.isNotBlank() }?.let { "uploads/$it" }
                ?: throw IOException("服务端报告已合并但未返回文件路径, 请重新上传")
            if (precheck.fileSize < 0) {
                throw IOException("服务端报告已合并但未返回文件大小, 请重新上传")
            }
            showMergeResult(mergedPath, precheck.fileSize)
            return
        }
        val uploadedChunks = precheck.uploadedChunks.filterNotNull()
        val pendingChunks = (0 until totalChunks).filterNot { uploadedChunks.contains(it) }

        // 整个文件的上传进度: 已上传字节数 + 各分片实时增量
        val uploadedBytes = AtomicLong(uploadedChunks.sumOf { chunkLength(it, fileSize) })
        // 分片回调的是该分片的累计字节, 与上次相减才是本次增量
        val lastChunkBytes = ConcurrentHashMap<Int, Long>()
        val finishedChunks = AtomicInteger(uploadedChunks.size)
        // 进度 UI 节流, 多个分片并发回调时只保留最后一次刷新
        val lastProgressTime = AtomicLong(0L)

        // 2. 并发上传剩余分片, 信号量限制并发数避免挤占带宽
        coroutineScope {
            /*context.contentResolver.openInputStream(fileUri)?.use { input ->
                var skipped = 0L
                pendingChunks.map{ chunkIndex ->
                    val offset = chunkIndex * CHUNK_SIZE.toLong()
                    while (skipped < offset) {
                        val s = input.skip(offset - skipped)
                        if (s <= 0) return@use  // 跳过头了或流结束
                        skipped += s
                    }
                    val buffer = ByteArray(CHUNK_SIZE)
                    var read = 0
                    while (read < CHUNK_SIZE) {
                        val r = input.read(buffer, read, CHUNK_SIZE - read)
                        if (r == -1) break
                        read += r
                    }
                    if (read != 0) {
                        val chunkBytes = buffer.copyOf(read)
                        val chunkBody = ChunkByteRequestBody(
                            chunkBytes = chunkBytes,
                           mediaType = "application/octet-stream".toMediaTypeOrNull(),
                            listener = { onProgress ->
                                showProgress(offset, fileSize, finishedChunks.get(), totalChunks)
                            }
                        )
                        val result = Post<ChunkResult>(SERVER_URL) {
                            param("fileMd5", fileMd5)
                            param("chunkIndex", chunkIndex.toString())
                            param("totalChunks", totalChunks.toString())
                            param("file", filename, chunkBody)
                        }.await()
                        // 参数非法/保存失败时服务端返回 400 或 success=false, 都按失败处理以便重试;
                        // 分片正被合并占用时服务端回 success=false + retryable=true, 同样走这条重试路径
                        if (!result.success) {
                            throw IOException(result.error ?: "分片 $chunkIndex 上传失败")
                        }
                    }
                    finishedChunks.incrementAndGet()
                }
                return@coroutineScope
            }*/
            val semaphore = Semaphore(MAX_CONCURRENT_CHUNKS)
            pendingChunks.map { chunkIndex ->
                async {
                    semaphore.withPermit {
                        uploadChunk(
                            context = context,
                            fileUri = fileUri,
                            fileMd5 = fileMd5,
                            filename = filename,
                            fileSize = fileSize,
                            chunkIndex = chunkIndex,
                            totalChunks = totalChunks
                        ) { currentBytes ->
                            val lastBytes = lastChunkBytes.put(chunkIndex, currentBytes) ?: 0L
                            val uploaded = uploadedBytes.addAndGet(currentBytes - lastBytes)
                            // 进度回调约每 8KB 一次(5MB 分片约 640 次), 不节流会刷爆主线程消息队列导致掉帧
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastProgressTime.get() >= PROGRESS_INTERVAL) {
                                lastProgressTime.set(now)
                                showProgress(uploaded, fileSize, finishedChunks.get(), totalChunks)
                            }
                        }
                    }
                    finishedChunks.incrementAndGet()
                }
            }.awaitAll()
        }

        // 3. 通知服务端合并: 服务端会校验分片是否齐全, 缺片返回 400 + missingChunks
        mergeFileOnServer(fileMd5, totalChunks, filename, fileSize)
    }

    /**
     * 上传单个分片
     *
     * 连接被服务端中断/写入超时都会抛异常(见 [ChunkStreamRequestBody]), 此处重试;
     * 每次重试必须重新创建 body 并重新打开文件流: 流只能被消费一次
     */
    private suspend fun uploadChunk(
        context: Context,
        fileUri: Uri,
        fileMd5: String,
        filename: String,
        fileSize: Long,
        chunkIndex: Int,
        totalChunks: Int,
        onProgress: (currentBytes: Long) -> Unit
    ) {
        withContext(Dispatchers.IO) {
            repeat(MAX_CHUNK_RETRY) { attempt ->
                try {
                    // 重置该分片的进度基准, 避免重试时进度倒退成负数
                    onProgress(0L)
                    uploadChunkOnce(
                        context = context,
                        fileUri = fileUri,
                        fileMd5 = fileMd5,
                        filename = filename,
                        fileSize = fileSize,
                        chunkIndex = chunkIndex,
                        totalChunks = totalChunks,
                        onProgress = onProgress
                    )
                    return@withContext
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (attempt == MAX_CHUNK_RETRY - 1) throw e
                    delay(RETRY_INTERVAL * (attempt + 1))
                }
            }
        }
    }

    /**
     * 上传单个分片(单次尝试)
     *
     * 每个分片必须独立打开文件流: 多分片共用一个流会因并发读写导致数据错乱
     */
    private suspend fun CoroutineScope.uploadChunkOnce(
        context: Context,
        fileUri: Uri,
        fileMd5: String,
        filename: String,
        fileSize: Long,
        chunkIndex: Int,
        totalChunks: Int,
        onProgress: (currentBytes: Long) -> Unit
    ) {
        // contentResolver打开是AutoCloseInputStream 会在关闭时自动调用 inputStream.close()，这是一次性流, 不能重复使用
        val inputStream = context.contentResolver.openInputStream(fileUri)
            ?: throw IOException("无法打开文件: $fileUri")
        inputStream.use {
            val chunkBody = ChunkStreamRequestBody(
                inputStream = it,
                fileLength = fileSize,
                startOffset = chunkIndex * CHUNK_SIZE.toLong(),
                chunkSize = CHUNK_SIZE.toLong(),
                mediaType = "application/octet-stream".toMediaTypeOrNull(),
                listener = { currentBytes-> onProgress(currentBytes) }
            )
            val result = Post<ChunkResult>(SERVER_URL) {
                param("fileMd5", fileMd5)
                param("chunkIndex", chunkIndex.toString())
                param("totalChunks", totalChunks.toString())
                param("file", filename, chunkBody)
            }.await()
            // 参数非法/保存失败时服务端返回 400 或 success=false, 都按失败处理以便重试;
            // 分片正被合并占用时服务端回 success=false + retryable=true, 同样走这条重试路径
            if (result.success !=1) {
                throw IOException(result.error ?: "分片 $chunkIndex 上传失败")
            }
        }
    }

    /** 分片的实际字节数, 最后一个分片可能小于分片大小 */
    private fun chunkLength(chunkIndex: Int, fileSize: Long): Long {
        val startOffset = chunkIndex * CHUNK_SIZE.toLong()
        return minOf(fileSize - startOffset, CHUNK_SIZE.toLong()).coerceAtLeast(0)
    }

    private fun showProgress(uploadedBytes: Long, fileSize: Long, finishedChunks: Int, totalChunks: Int) {
        val progress = if (fileSize <= 0) 0 else (uploadedBytes * 100 / fileSize).toInt()
        binding.seek.post {
            if (!isAdded) return@post
            binding.seek.progress = progress
            binding.tvProgress.text = buildString {
                append("上传进度: $progress%  已完成分片: $finishedChunks/$totalChunks")
                append("\n\n文件大小: ${Formatter.formatFileSize(requireContext(), fileSize)}")
                append("  已上传: ${Formatter.formatFileSize(requireContext(), uploadedBytes)}")
            }
        }
    }

    private fun uploadFile() {
        scopeNetLife {
            Post<String>(Api.UPLOAD) {
                param("file", getRandomFile())
                addUploadListener(object : ProgressListener() {
                    override fun onProgress(p: Progress) {
                        binding.seek.post {
                            binding.seek.progress = p.progress()
                            binding.tvProgress.text = "上传进度: ${p.progress()}% 上传速度: ${p.speedSize()}     " + "\n\n文件大小: ${p.totalSize()}  已上传: ${p.currentSize()}  剩余大小: ${p.remainSize()}" + "\n\n已使用时间: ${p.useTime()}  剩余时间: ${p.remainTime()}"
                        }
                    }
                })
            }.await()
        }
    }

    private fun uploadUri(uri: Uri?) {
        scopeNetLife {
            Post<String>(Api.UPLOAD) {
                param("file", uri)
                addUploadListener(object : ProgressListener() {
                    override fun onProgress(p: Progress) {
                        binding.seek.post {
                            binding.seek.progress = p.progress()
                            binding.tvProgress.text = "上传进度: ${p.progress()}% 上传速度: ${p.speedSize()}     " + "\n\n文件大小: ${p.totalSize()}  已上传: ${p.currentSize()}  剩余大小: ${p.remainSize()}" + "\n\n已使用时间: ${p.useTime()}  剩余时间: ${p.remainTime()}"
                        }
                    }
                })
            }.await()
        }
    }

    /** 生成指定大小的随机文件 */
    private fun getRandomFile(): File {
        val file = File(requireContext().filesDir, "uploadFile.apk")
        // 本演示项目的Mock服务不支持太大的文件, 可能会OOM溢出, 实际接口请求不存在
        RandomFileUtils.createRandomFile(file, 30, RandomFileUtils.FileSizeUnit.MB)
        return file
    }

    override fun initData() {
    }

    companion object {
        private const val TAG = "UploadFileFragment"

        /** 分片大小, 服务端 php.ini 上限 100M, 已实测 5MB/30MB 均可 */
        private const val CHUNK_SIZE = 5 * 1024 * 1024

        /**
         * 同时上传的分片数
         * 注意: index.php 每个请求都会对分片目录加 flock 排他锁, 服务端是串行落盘的
         * 并发只对网络传输有效, 若出现"无法锁定分片存储目录"(500) 可以降到 1
         */
        private const val MAX_CONCURRENT_CHUNKS = 3

        /** 单个分片的最大重试次数 */
        private const val MAX_CHUNK_RETRY = 3

        /** 重试退避基数(毫秒), 每次重试乘尝试次数 */
        private const val RETRY_INTERVAL = 1000L

        /**
         * 合并失败的重试退避基数(毫秒)
         *
         * 服务端遇到并发合并时会先轮询 .done 约 4s 再返回 503, 退避太短会让重试白白打回去;
         * 三次重试覆盖 4s(轮询) + 5s + 4s(轮询) + 10s + 4s(轮询) 约 27s
         */
        private const val MERGE_RETRY_INTERVAL = 5000L

        /** 上传进度刷新的最小间隔(毫秒) */
        private const val PROGRESS_INTERVAL = 100L

        /**
         * 合并请求的读超时(秒)
         *
         * 服务端是单次拷贝整文件后才返回响应, 期间不会发出任何字节,
         * 沿用 App.kt 里 30s 的全局 readTimeout 会把大文件合并误判为超时
         */
        private const val MERGE_READ_TIMEOUT = 300L

        /** 服务端要求的 fileMd5 格式 */
        private val MD5_REGEX = Regex("[a-fA-F0-9]{32}")

        private const val SERVER_URL = "http://192.168.1.100/upchunk/index.php"
    }
}
