# 分片上传

大文件上传通常需要分片: 突破服务端单请求大小限制、支持断点续传、失败只重传单个分片。

框架提供两个分片请求体, 分别适用于不同场景:

| 请求体 | 数据源 | 内存占用 | 可重复写 | 适用场景 |
|-|-|-|-|-|
| `ChunkByteRequestBody` | `ByteArray` | 整片大小 | 是 | 需要重试、拦截器多的环境 |
| `ChunkStreamRequestBody` | `InputStream` 或 `File` | 8KB 缓冲 | 否(流模式) | 大文件、低内存 |

完整示例见 `sample` 模块的 `UploadFileFragment.kt`。

## 服务端协议

文档中的示例使用 PHP 服务端, 约定三个接口:

| 接口 | 参数 | 返回 |
|-|-|-|
| `GET ?action=check` | `fileMd5` | `{success, uploadedChunks:[Int], merged, filePath, fileSize, error}` |
| `POST action=upload` | `fileMd5, chunkIndex, totalChunks, file` | `{success, error}` |
| `POST action=merge` | `fileMd5, totalChunks, fileName, fileSize` | `{success, filePath, fileSize, error}` |

`uploadedChunks` 让客户端跳过已接收的分片实现断点续传; `merged=true` 表示之前已合并完成(例如上次合并响应丢失), 客户端可直接展示结果。

## 上传流程

```kotlin
private suspend fun uploadChunkFile(context: Context, fileUri: Uri) {
    val fileInfo = withContext(Dispatchers.IO) { context.getFileInfoFromUri(fileUri) }
    val fileMd5 = fileInfo.fileMd5
    val fileSize = fileInfo.fileSize
    val filename = fileInfo.fileName ?: "chunk_${fileMd5.take(8)}.bin"
    val totalChunks = ceil(fileSize.toDouble() / CHUNK_SIZE).toInt()

    // 1. 预检
    val precheck = precheckFromServer(fileMd5)
    if (precheck.merged) {
        showMergeResult(precheck.filePath!!, precheck.fileSize)
        return
    }
    val uploadedChunks = precheck.uploadedChunks.filterNotNull()
    val pendingChunks = (0 until totalChunks).filterNot(uploadedChunks::contains)

    // 2. 上传剩余分片(二选一, 见下文)
    coroutineScope { /* ... */ }

    // 3. 通知合并
    mergeFileOnServer(fileMd5, totalChunks, filename, fileSize)
}
```

## ByteArray 分片上传

单个分片读入内存后封装为 `ChunkByteRequestBody` 上传。body 可重复写, 因此拦截器提前读取不会导致 EOF, 重试也无需重建 body。缺点是每片占用整片内存。

```kotlin
context.contentResolver.openInputStream(fileUri)?.use { input ->
    var consumed = 0L
    pendingChunks.forEach { chunkIndex ->
        val offset = chunkIndex * CHUNK_SIZE.toLong()
        // 只跳过服务端已接收的分片, consumed 同时累计 skip 和 read
        while (consumed < offset) {
            val skipped = input.skip(offset - consumed)
            if (skipped <= 0) throw IOException("无法定位到分片 $chunkIndex")
            consumed += skipped
        }
        // 按实际长度精确分配, 最后一片可能小于 CHUNK_SIZE
        val chunkBytes = ByteArray(chunkLength(chunkIndex, fileSize).toInt())
        var read = 0
        while (read < chunkBytes.size) {
            val r = input.read(chunkBytes, read, chunkBytes.size - read)
            if (r == -1) break
            read += r
        }
        if (read != chunkBytes.size) throw IOException("分片 $chunkIndex 读取不完整")
        consumed += read

        val chunkBody = ChunkByteRequestBody(chunkBytes, "application/octet-stream".toMediaTypeOrNull())
        Post<ChunkResult>(SERVER_URL) {
            param("fileMd5", fileMd5)
            param("chunkIndex", chunkIndex.toString())
            param("totalChunks", totalChunks.toString())
            param("file", filename, chunkBody)
        }.await()
    }
}
```

`ChunkByteRequestBody.writeTo` 按 8KB 分块写入, 每块回调一次进度。不要改成一次 `sink.write(chunkBytes)` 写完: OkHttp 的 `RealBufferedSink` 每次 `write()` 后会 `emitCompleteSegments()`, 一次写入整个数组会让 okio Buffer 瞬间多占一片内存。

## InputStream 分片上传

每个分片独立打开流, 用 `ChunkStreamRequestBody` 边读边发, 内存恒定 8KB。

```kotlin
val semaphore = Semaphore(MAX_CONCURRENT_CHUNKS)
pendingChunks.map { chunkIndex ->
    async {
        semaphore.withPermit {
            withContext(Dispatchers.IO) {
                repeat(MAX_CHUNK_RETRY) { attempt ->
                    try {
                        val inputStream = context.contentResolver.openInputStream(fileUri)
                            ?: throw IOException("无法打开文件: $fileUri")
                        inputStream.use {
                            val chunkBody = ChunkStreamRequestBody(
                                inputStream = it,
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
                                okHttpClient = chunkOkHttpClient
                                addUploadListener(object : ProgressListener(PROGRESS_INTERVAL) {
                                    override fun onProgress(p: Progress) { /* 聚合进度 */ }
                                })
                            }.await()
                            if (result.success != 1) throw IOException(result.error ?: "上传失败")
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
    }
}.awaitAll()
```

要点:

- 每个分片必须独立 `openInputStream`, 共用流会因并发读写导致数据错乱
- `InputStream` 是一次性资源, 每次重试都要重新打开并重建 body
- `ChunkStreamRequestBody.isOneShot()` 在流模式下返回 `true`, 禁止 OkHttp 静默重试(重试时流已消费, 再写就是错乱数据); 重试由调用方 `repeat` 完成
- `CancellationException` 必须单独 catch 并立即抛出, 否则协程取消会被误当网络失败去重试

### File 模式

如果已有本地文件路径, 可不传 `inputStream` 而传 `file`, 内部用 `RandomAccessFile.seek(startOffset)` 定位, 是 O(1) 的; 而 `InputStream` 模式每次从流开头 `skip` 到 offset, 大文件靠后的分片是 O(N)。

```kotlin
val chunkBody = ChunkStreamRequestBody(
    file = File(path),
    fileLength = fileSize,
    startOffset = chunkIndex * CHUNK_SIZE.toLong(),
    chunkSize = CHUNK_SIZE.toLong()
)
```

File 模式每次 `writeTo` 都新开文件句柄, 可安全重复写, `isOneShot()` 返回 `false`。

## 拦截器导致 EOF 的问题

Chucker 等日志拦截器为了记录请求体会提前调用 `writeTo` 把 `InputStream` 读到 EOF, 真正发送时只剩空数据, 表现为上传失败且异常 message 为 null。

`isOneShot()` 拦不住这类拦截器 —— 它只告知 OkHttp 不要静默重试。正确做法是给分片请求配一个不含日志拦截器的专用 client:

```kotlin
companion object {
    private val chunkOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder().toNetOkhttp().build()
    }
}
```

```kotlin
Post<ChunkResult>(SERVER_URL) {
    okHttpClient = chunkOkHttpClient  // 不添加 Chucker/Monitor 等拦截器
    // ...
}
```

必须全局共享该实例, 不要每个分片 `new OkHttpClient()` —— 旧 client 的连接池和线程池不会立即释放, 多分片会累积泄漏。

ByteArray 模式不存在此问题, body 可重复写。

## 并发与性能

服务端对分片目录加排他锁串行落盘时, 并发只加速网络传输, 不加速存储。示例服务端的并发数为 3:

```kotlin
private const val CHUNK_SIZE = 5 * 1024 * 1024
private const val MAX_CONCURRENT_CHUNKS = 3
private const val MAX_CHUNK_RETRY = 3
private const val RETRY_INTERVAL = 1000L
```

- 出现"无法锁定分片存储目录"(500) 时把并发降到 1, 改为顺序上传
- 移动网络总带宽共享, 并发不会让带宽翻倍, 只是瓜分
- 顺序上传内存更省、进度单调、无竞态; ByteArray 模式一次只持有一片

## 进度聚合

分片并发时各分片进度回调交错, 需要聚合成全局进度。用 `ConcurrentHashMap` 记录每个分片的上次字节数, 取增量累加:

```kotlin
val uploadedBytes = AtomicLong(uploadedChunks.sumOf { chunkLength(it, fileSize) })
val lastChunkBytes = ConcurrentHashMap<Int, Long>()

// 回调中
val lastBytes = lastChunkBytes.put(chunkIndex, p.currentByteCount) ?: 0L
val uploaded = uploadedBytes.addAndGet(p.currentByteCount - lastBytes)
```

重试时新请求进度从 0 开始, 会在 `repeat` 开头产生负增量, 需先扣回该分片已累计的值:

```kotlin
lastChunkBytes.remove(chunkIndex)?.let { uploadedBytes.addAndGet(-it) }
```

ByteArray 顺序模式改用基准快照 `baseBytes = uploadedBytes.get()`, 进度 = `baseBytes + p.currentByteCount`, 分片成功后 `uploadedBytes.addAndGet(实际字节数)`, 不操作 `lastChunkBytes`, 因此重试无需清理。

进度回调建议设置间隔, 避免高频刷新刷爆主线程消息队列:

```kotlin
addUploadListener(object : ProgressListener(PROGRESS_INTERVAL) { /* ... */ })
```

## 合并校验

合并请求不能沿用全局 30s 读超时 —— 服务端拷贝整个文件期间不返回任何字节, 大文件会被误判超时。示例中单独设置:

```kotlin
Post<MergeResult>(SERVER_URL) {
    setClient { readTimeout(MERGE_READ_TIMEOUT, TimeUnit.SECONDS) }
    param("action", "merge")
    // ...
}.await()
```

合并完成后校验服务端文件大小与本地一致, 不一致按失败处理。合并接口用 `.done` 标记做了幂等, 网络失败(含服务端 503 "正在合并")可安全退避重试, 业务失败(缺片/大小不符)重试无意义。
