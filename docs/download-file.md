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

开启 `setDownloadResume()` 后, 未完成的文件始终保存为 `文件名.downloading`, 失败或取消时会保留该文件。下次请求相同文件会自动读取临时文件长度并发送 `Range` 请求继续下载, 完成后重命名为目标文件。需要服务端支持 `Range`, 且必须指定 `setDownloadFileName` 或给 `setDownloadDir` 传入完整文件路径。若服务端返回 `200` 或 `Content-Range` 起始位置不匹配, 会自动改为全量覆盖下载。

服务端返回 `ETag` 或 `Last-Modified` 时, 校验值会记录在 `文件名.downloading.meta` 中, 下次续传请求会附带 `If-Range`。如果服务端文件已变更, 服务端会返回 `200` 而不是 `206`, 客户端随即全量覆盖, 避免不同版本的文件被拼接。`.meta` 文件与临时文件同生命周期, 下载完成后自动删除。

## 重复下载

防止重复下载有以下方式

| 函数     | 描述                                                      |
| -------- | --------------------------------------------------------- |
| 文件判断 | 判断本地是否存在同名文件                                  |
| 缓存模式 | 开启缓存, 占用设备两份空间(缓存/下载成功文件都占空间)     |
| MD5校验  | 服务器返回`Content-MD5`, 客户端开启`setDownloadMd5Verify` |