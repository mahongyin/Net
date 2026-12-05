package com.drake.net.sample.ui.fragment

import android.app.Activity
import android.content.Context
import android.net.Uri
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
import com.drake.net.okhttp.toNetOkhttp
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
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil


class UploadFileFragment : EngineFragment<FragmentUploadFileBinding>(R.layout.fragment_upload_file) {

    private var type : Int = 0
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
                    // 使用流式上传 内存平稳几乎无波动无占用；byte数组上传的内存占用多5-25MB左右波动
                    uploadChunkFile(requireContext(), it.uri!!,type==1)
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
            }.catch { t ->
                TipUtils.toast("分片上传失败: ${t.message}")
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
            type = 0
            videoSelectLauncher.launch(null)
        }
        binding.btnChunkFile.setOnLongClickListener {
            type = 1
            videoSelectLauncher.launch(null)
            return@setOnLongClickListener true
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
        if (info.success != 1) throw IOException("服务端预检失败: ${info.error}")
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
            val msg = buildString {
                append("分片合并完成: 100%")
                append("\n文件路径: $filePath")
                append("\n文件大小: ${Formatter.formatFileSize(requireContext(), fileSize)}")
            }
            Log.i("mhyLog", msg);
            binding.seek.progress = 100
            binding.tvProgress.text = msg
        }
    }

    /**
     * 分片上传
     *
     * 整个流程必须在协程中执行: 阻塞等待(如 .await)主线程会直接导致 ANR
     */
    private suspend fun uploadChunkFile(context: Context, fileUri: Uri, useStream: Boolean = false) {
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
        // 已上传的分片
        val uploadedChunks = precheck.uploadedChunks.filterNotNull()
        // 未完的分片
        val pendingChunks = (0 until totalChunks).filterNot { uploadedChunks.contains(it) }

        // 整个文件的上传进度: 已上传字节数 + 各分片实时增量
        val uploadedBytes = AtomicLong(uploadedChunks.sumOf { chunkLength(it, fileSize) })
        // 已完成分片数: 已上传 + 正在上传, 用于进度百分比计算
        val finishedChunks = AtomicInteger(uploadedChunks.size)

        // 2. 顺序上传剩余分片: 每片读进 ByteArray 后上传, 避免流式 body 被拦截器提前读到 EOF
        coroutineScope {//BufferedInputStream(inputStream)
            if (!useStream) {
                //case1 将分片 byte 数组封装成 RequestBody, 顺序上传
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(fileUri)?.use { input ->
                        // 记录流已消费字节数(skip + read), 只跳过服务端已接收的分片
                        var consumed = 0L
                        pendingChunks.forEach { chunkIndex ->
                            val offset = chunkIndex * CHUNK_SIZE.toLong()
                            while (consumed < offset) {
                                val skippedBytes = input.skip(offset - consumed)
                                if (skippedBytes <= 0) throw IOException("无法定位到分片 $chunkIndex 的起始位置 $offset")
                                consumed += skippedBytes
                            }
                            // 按实际长度精确分配, 避免 ByteArray(CHUNK_SIZE) + copyOf 的双份内存
                            val length = chunkLength(chunkIndex, fileSize).toInt()
                            val chunkBytes = ByteArray(length)
                            var read = 0
                            while (read < length) {
                                val r = input.read(chunkBytes, read, length - read)
                                if (r == -1) break
                                read += r
                            }
                            if (read != length) {
                                throw IOException("分片 $chunkIndex 读取不完整: $read/$length, offset=$offset")
                            }
                            consumed += read
                            // 当前分片开始前的累计字节, 进度 = base + 分片内实时字节
                            val baseBytes = uploadedBytes.get()
                            // byte body 可重复写, 重试无需重开流/重建 body
                            run {
                                repeat(MAX_CHUNK_RETRY) { attempt ->
                                    try {
                                        val chunkBody = ChunkByteRequestBody(
                                            chunkBytes = chunkBytes,
                                            mediaType = "application/octet-stream".toMediaTypeOrNull()
                                        )
                                        val result = Post<ChunkResult>(SERVER_URL) {
                                            param("fileMd5", fileMd5)
                                            param("chunkIndex", chunkIndex.toString())
                                            param("totalChunks", totalChunks.toString())
                                            param("file", filename, chunkBody)
                                            addUploadListener(object : ProgressListener() {
                                                override fun onProgress(p: Progress) {
                                                    //p.currentByteCount 统计的是整个 multipart body（含 boundary 和 form 字段），不是纯分片字节，有几百字节偏差，5MB 分片可忽略。
                                                    showProgress(
                                                        p,
                                                        baseBytes + p.currentByteCount,
                                                        fileSize,
                                                        finishedChunks.get(),
                                                        totalChunks
                                                    )
                                                }
                                            })
                                        }.await()
                                        // 参数非法/保存失败时服务端返回 400 或 success=false, 都按失败处理以便重试;
                                        // 分片正被合并占用时服务端回 success=false + retryable=true, 同样走这条重试路径
                                        if (result.success != 1) {
                                            throw IOException(
                                                result.error ?: "分片 $chunkIndex 上传失败"
                                            )
                                        }
                                        return@run
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        if (attempt == MAX_CHUNK_RETRY - 1) throw e
                                        delay(RETRY_INTERVAL * (attempt + 1))
                                    }
                                }
                            }
                            uploadedBytes.addAndGet(read.toLong())
                            finishedChunks.incrementAndGet()
                        }
                        //return@coroutineScope
                    }
                }
            } else {
                //case2 用InputStream的流式分片上传
                // 分片回调的是该分片的累计字节, 与上次相减才是本次增量
                val lastChunkBytes = ConcurrentHashMap<Int, Long>()
                val semaphore = Semaphore(MAX_CONCURRENT_CHUNKS)/*并发闸门，最多 3 个分片同时在传*/
                pendingChunks.map { chunkIndex ->/*每个待传分片启动一个子协程*/
                    async {
                        semaphore.withPermit {/*抢许可证，抢不到就挂起等待*/
                            withContext(Dispatchers.IO) {/*切到 IO 线程池执行阻塞操作*/
                                repeat(MAX_CHUNK_RETRY) { attempt ->
                                    // 重试时新请求进度从 0 开始, 先扣回上次累计值, 否则总进度会倒退
                                    lastChunkBytes.remove(chunkIndex)
                                        ?.let { uploadedBytes.addAndGet(-it) }
                                    try {
                                        // 每个分片必须独立打开文件流: 多分片共用一个流会因并发读写导致数据错乱 每次重试都重新打开——因为流是一次性的，被消费过就不能再用
                                        // contentResolver打开是AutoCloseInputStream 会在关闭时自动调用 inputStream.close()，这是一次性流, 不能重复使用
                                        val inputStream =
                                            context.contentResolver.openInputStream(fileUri)
                                                ?: throw IOException("无法打开文件: $fileUri")
                                        inputStream.use {/*use{}自动关闭流（含异常路径）*/
                                            val chunkBody = ChunkStreamRequestBody(
                                                inputStream = inputStream,
                                                fileLength = fileSize,
                                                startOffset = chunkIndex * CHUNK_SIZE.toLong(),
                                                chunkSize = CHUNK_SIZE.toLong(),
                                                mediaType = "application/octet-stream".toMediaTypeOrNull()
                                            )
                                            val result = Post<ChunkResult>(SERVER_URL) {
                                                param("fileMd5", fileMd5)
                                                param("chunkIndex", chunkIndex.toString())
                                                param("totalChunks", totalChunks.toString())
                                                param("file", filename, chunkBody)
                                                // 复用专用 client: 不含会消费 InputStream 的日志拦截器, 且共享连接池/线程池
                                                //mhyTag 重点！！ 用新的实例, 避免被全局的OkHttpClient拦截器消费inputStream
                                                okHttpClient = chunkOkHttpClient
                                                addUploadListener(object :
                                                    ProgressListener(PROGRESS_INTERVAL) {
                                                    override fun onProgress(p: Progress) {
                                                        val lastBytes = lastChunkBytes.put(
                                                            chunkIndex,
                                                            p.currentByteCount
                                                        ) ?: 0L
                                                        val uploaded =
                                                            uploadedBytes.addAndGet(p.currentByteCount - lastBytes)
                                                        showProgress(
                                                            p,
                                                            uploaded,
                                                            fileSize,
                                                            finishedChunks.get(),
                                                            totalChunks
                                                        )
                                                    }
                                                })
                                            }.await()
                                            // 参数非法/保存失败时服务端返回 400 或 success=false, 都按失败处理以便重试;
                                            // 分片正被合并占用时服务端回 success=false + retryable=true, 同样走这条重试路径
                                            if (result.success != 1) {
                                                throw IOException(
                                                    result.error ?: "分片 $chunkIndex 上传失败"
                                                )
                                            }
                                        }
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
                        finishedChunks.incrementAndGet()/*完成计数 +1*/
                    }
                }.awaitAll()/*等待所有分片协程，异常在此集中抛出*/
            }
        }
        // 3. 通知服务端合并: 服务端会校验分片是否齐全, 缺片返回 400 + missingChunks
        mergeFileOnServer(fileMd5, totalChunks, filename, fileSize)
    }


    /** 分片的实际字节数, 最后一个分片可能小于分片大小 */
    private fun chunkLength(chunkIndex: Int, fileSize: Long): Long {
        val startOffset = chunkIndex * CHUNK_SIZE.toLong()
        return minOf(fileSize - startOffset, CHUNK_SIZE.toLong()).coerceAtLeast(0)
    }

    /**
     * 当前分片 和总文件进度
     */
    private fun showProgress(p :Progress, uploadedBytes: Long, fileSize: Long, finishedChunks: Int, totalChunks: Int) {
        val progress = if (fileSize <= 0) 0 else (uploadedBytes * 100 / fileSize).toInt()
        val msg = buildString {
            append("\n总进度: ${progress}% 已完成分片$finishedChunks/$totalChunks 已上传: ${Formatter.formatFileSize(requireContext(), uploadedBytes)}/${Formatter.formatFileSize(requireContext(), fileSize)}")
            append("\n当前分片: ${p.progress()}% 已上传: ${p.currentSize()}/${p.totalSize()} 剩余: ${p.remainSize()} 速度: ${p.speedSize()}/s")
            //append("\n已使用时间: ${p.useTime()}  剩余时间: ${p.remainTime()}")
        }
        Log.i("mhyLog", msg)
        binding.seek.post {
            if (!isAdded) return@post
            binding.seek.progress = progress
            binding.tvProgress.text = msg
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
        private const val PROGRESS_INTERVAL = 500L

        /**
         * 合并请求的读超时(秒)
         *
         * 服务端是单次拷贝整文件后才返回响应, 期间不会发出任何字节,
         * 沿用 App.kt 里 30s 的全局 readTimeout 会把大文件合并误判为超时
         */
        private const val MERGE_READ_TIMEOUT = 300L

        /** 服务端要求的 fileMd5 格式 */
        private val MD5_REGEX = Regex("[a-fA-F0-9]{32}")

        /**
         * 分片上传专用 client: 不含 Chucker/Monitor 等会提前消费 InputStream 的日志拦截器,
         * 供所有分片共享连接池与线程池。原写法每个分片/每次重试都 new 一个,
         * 旧 client 的连接池和线程不会立即释放, 大文件多分片时会累积泄漏。
         */
        private val chunkOkHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder().toNetOkhttp().build()
        }

        private const val SERVER_URL = "http://192.168.1.14/upchunk/index.php"
    }
}
