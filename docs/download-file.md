泛型改为`File`即可

```kotlin
scopeNetLife {
    val file = Get<File>(Api.DOWNLOAD).await()
}
```

## 下载选项

丰富的下载定制方案, 并且在不断更新

```kotlin
scopeNetLife {
    val file =
        Get<File>("https://github.com/liangjingkanji/Net/releases/latest/download/net-sample.apk") {
            setDownloadFileName("net.apk")
            setDownloadDir(requireContext().filesDir)
            setDownloadMd5Verify()
        }.await()
}
```

| 配置选项                    | 描述                                                         |
| --------------------------- | ------------------------------------------------------------ |
| addDownloadListener         | [下载进度监听器](progress.md)                                |
| setDownloadFileName         | 下载文件名                                                   |
| setDownloadDir              | 下载目录  |
| setDownloadMd5Verify        | 下载文件MD5校验 |
| setDownloadFileNameConflict | 下载文件同名冲突解决 |
| setDownloadFileNameDecode   | 文件名Url解码中文 |
| setDownloadTempFile         | 临时文件名     |
| setDownloadResume           | 断点续传 |

## 断点续传

```kotlin
scopeNetLife {
    val file = Get<File>(Api.DOWNLOAD) {
        setDownloadFileName("net.apk")
        setDownloadDir(requireContext().filesDir)
        setDownloadResume()
    }.await()
}
```

开启 `setDownloadResume()` 后, 未完成的文件始终保存为 `文件名.downloading`, 失败或取消时会保留该文件。下次请求相同文件会自动读取临时文件长度并发送 `Range` 请求继续下载, 完成后重命名为目标文件。

!!! note "使用条件"
    需要服务端支持 `Range`, 且必须指定 `setDownloadFileName` 或给 `setDownloadDir` 传入完整文件路径 —— 请求发出前就要确定临时文件路径, 否则无法计算续传偏移。

### 请求与响应

续传信息由 `NetOkHttpInterceptor` 在请求发出前生成: 读取 `.downloading` 临时文件长度作为偏移 `offset`, 从 `.meta` 文件读取校验值, 然后添加请求头:

| 请求头 | 值 |
|-|-|
| `Range` | `bytes=<offset>-` |
| `If-Range` | 服务端的 `ETag` 或 `Last-Modified` |

只有服务端返回 `206` 且 `Content-Range` 的起始位置与 `offset` 一致才算有效续传, 客户端用 `RandomAccessFile.seek(offset)` 追加写入。下列情况自动改为全量覆盖(从 0 重新写并截断临时文件):

- 服务端返回 `200`(不支持 Range)
- 服务端文件已变更, 返回 `200` 而非 `206`
- `206` 但 `Content-Range` 起始位置不匹配

!!! tip "防文件版本拼接"
    服务端返回 `ETag` 或 `Last-Modified` 时会写入 `文件名.downloading.meta`, 下次请求作为 `If-Range` 发出。文件变更后服务端返回 `200`, 客户端随即全量覆盖, 避免把不同版本的文件拼在一起。`.meta` 与临时文件同生命周期, 下载完成后自动删除。

### 文件生命周期

| 文件 | 说明 |
|-|-|
| `net.apk` | 目标文件, 下载完成后由临时文件重命名而来 |
| `net.apk.downloading` | 临时文件, 下载中/失败/取消时保留, 续传写入目标 |
| `net.apk.downloading.meta` | 校验值伴随文件, 与临时文件同生命周期 |

取消请求时临时文件会被保留以便下次续传; 未开启续传的普通下载(`setDownloadTempFile`)在取消时会删除临时文件。

### 与 MD5 校验配合

开启 `setDownloadMd5Verify()` 后, 若目标文件已存在且其 MD5 与服务端 `Content-MD5` 响应头一致, 直接返回该文件, 不会发起下载, 也不会清理续传临时文件。详见本文档开头的下载选项表格。

## 重复下载

防止重复下载有以下方式

| 函数     | 描述                                                      |
| -------- | --------------------------------------------------------- |
| 文件判断 | 判断本地是否存在同名文件                                  |
| 缓存模式 | 开启缓存, 占用设备两份空间(缓存/下载成功文件都占空间)     |
| MD5校验  | 服务器返回`Content-MD5`, 客户端开启`setDownloadMd5Verify` |