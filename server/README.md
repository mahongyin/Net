大文件分片上传接口 提供三种接口实现：
php接口:python接口:node接口

# upchunk 分片上传服务接口文档

本目录提供三份等价实现：

| 文件 | 运行方式 | 依赖 |
| --- | --- | --- |
| `index.php` | PHP Web 服务器 / PHP 内置服务器 | PHP 扩展 `fileinfo`（建议）、`zip`（可选） |
| `index.py` | `python index.py [端口]` | 仅 Python 标准库，无需 pip 安装 |
| `index.js` | `node index.js [端口]` | 仅 Node.js 内置模块，无需 npm 安装 |

三者接口、参数、返回结构和存储目录完全一致，可替换使用。

---

## 一、运行与依赖

### 1. PHP 版本

```powershell
# PHP 内置服务器（在项目根目录执行）
php -S 127.0.0.1:8000 index.php
```

- PHP 版本：建议 7.4 及以上。
- 必需条件：`uploads/` 与 `uploads/chunks/` 目录可写。
- 扩展：
    - `fileinfo`：用于按文件内容嗅探 MIME；未启用时未知扩展名统一降级为 `bin`。
    - `zip` / `ZipArchive`：用于识别无扩展名的 docx/xlsx/pptx；未启用时按 `zip` 处理。
- Composer：不需要。
- Apache 部署时建议保留 `uploads/.htaccess` 禁止脚本执行；成品名带白名单扩展名，且可执行文件后缀会被降级为 `bin`。

### 2. Python 版本

```powershell
python index.py 8000
# 或
$env:PORT=8000; python index.py
```

- Python 版本：3.7 及以上（使用了 `ThreadingHTTPServer`、`time.time_ns`）。
- pip 依赖：**无**，全部使用标准库。
- Windows 下使用 `msvcrt` 文件锁，Linux/macOS 下使用 `fcntl` 文件锁，支持多进程共享同一 `uploads` 目录。
- 监听地址固定为 `0.0.0.0`，端口可用命令行参数或环境变量 `PORT` 指定，默认 `8000`。

### 3. Node.js 版本

```powershell
node index.js 8000
# 或
$env:PORT=8000; node index.js
```

- Node.js 版本：建议 14 及以上。
- npm 依赖：**无**，仅使用 `http` / `fs` / `path` / `crypto` 等内置模块。
- 不需要 `package.json` 或 `npm install`。
- 监听地址固定为 `0.0.0.0`，端口可用命令行参数或环境变量 `PORT` 指定，默认 `8000`。
- **限制**：会话锁是单进程内互斥。若同一份 `uploads` 目录被多个 Node 进程或多个实例共享，需要改用跨进程文件锁或外部互斥服务。

---

## 二、公共约定

### 请求

- 方法：`GET`、`POST`、`OPTIONS`；其他方法返回 `405`。
- `OPTIONS` 返回 `204`，用于 CORS 预检。
- 响应头固定包含：

```text
Access-Control-Allow-Origin: *
Access-Control-Allow-Methods: GET, POST, OPTIONS
Access-Control-Allow-Headers: Content-Type
Content-Type: application/json; charset=utf-8
```

- 参数来源（三者一致，优先级从高到低）：
    1. URL query string；
    2. `application/x-www-form-urlencoded` 请求体；
    3. `multipart/form-data` 表单字段（字段名同名）。
- 分片内容来源：
    - 原始二进制请求体：`Content-Type: application/octet-stream`；
    - 或 `multipart/form-data` 中名为 `file` 的字段。
- 所有响应均为 JSON。

### 状态码

| 状态码 | 含义 |
| --- | --- |
| `200` | 请求完成。业务性失败也用 `200`，通过 `success: 0` + `error` 表达，便于客户端读取结构化字段。 |
| `400` | 参数错误，如 `fileMd5` 格式不合法、`chunkIndex` 越界。 |
| `405` | 方法不允许，如 `merge` 或分片上传使用 GET。 |
| `500` | 服务端错误，如无法创建目录、无法保存文件。 |
| `503` | 并发合并冲突或标记写入失败；带 `Retry-After: 5`，客户端应退避重试。 |
| `204` | `OPTIONS` 预检。 |

> 兼容提示：PHP/Python 在“无法锁定分片存储目录”分支返回 `success: false`，Node 返回 `success: 0`；客户端建议按真假值判断，而非严格比较 `0`。

### 参数总表

| 参数 | 类型 | 必填 | 适用动作 | 说明 |
| --- | --- | --- | --- | --- |
| `action` | string | 否 | 全部 | `check` / `merge` / `gc`；省略表示上传分片。 |
| `fileMd5` | string | 除 `gc` 外必填 | 全部 | 32 位十六进制字符串，大小写不敏感，内部统一转小写。 |
| `chunkIndex` | int | 上传分片必填 | 上传分片 | 从 `0` 开始，必须满足 `0 <= chunkIndex < totalChunks`。 |
| `totalChunks` | int | 上传分片、`merge` 必填 | 上传分片、`merge` | 分片总数。`merge` 时范围 `1..20000`。 |
| `fileName` | string | 否 | `merge` | 客户端原始文件名，仅用于推导白名单扩展名和展示；落盘名由 `fileMd5` 决定。 |
| `fileSize` | int | 否 | `merge` | 客户端声明的完整文件字节数，用于提交前两道大小校验。 |
| `file` | binary | 上传分片必填（二选一） | 上传分片 | `multipart/form-data` 字段名；也可直接发送原始请求体。 |

---

## 三、接口说明

### 1. 上传分片（默认动作）

**请求**

```http
POST /?fileMd5=<32位hex>&chunkIndex=0&totalChunks=3
Content-Type: application/octet-stream

<分片二进制内容>
```

或：

```http
POST /
Content-Type: multipart/form-data; boundary=----xxx

------xxx
Content-Disposition: form-data; name="fileMd5"

0123456789abcdef0123456789abcdef
------xxx
Content-Disposition: form-data; name="chunkIndex"

0
------xxx
Content-Disposition: form-data; name="totalChunks"

3
------xxx
Content-Disposition: form-data; name="file"; filename="chunk0"
Content-Type: application/octet-stream

<分片二进制内容>
------xxx--
```

**成功响应 `200`**

```json
{
  "success": 1,
  "fileMd5": "0123456789abcdef0123456789abcdef",
  "chunkIndex": 0,
  "totalChunks": 3,
  "message": "分片上传成功"
}
```

**其他响应**

- 文件已合并后重传的分片会被忽略：

```json
{
  "success": 1,
  "fileMd5": "...",
  "chunkIndex": 0,
  "totalChunks": 3,
  "ignored": true,
  "message": "该文件已合并, 忽略重复分片"
}
```

- 分片正被合并占用、可重试：

```json
{
  "success": 1,
  "fileMd5": "...",
  "chunkIndex": 0,
  "totalChunks": 3,
  "retryable": true,
  "error": "分片正被合并占用, 请重试"
}
```

> 注意：该分支 `success` 为 `1` 但带 `retryable: true`，客户端应优先检查 `retryable`。

---

### 2. 检查上传进度 `action=check`

**请求**

```http
GET /?action=check&fileMd5=<32位hex>
```

**未合并响应 `200`**

```json
{
  "success": 1,
  "fileMd5": "0123456789abcdef0123456789abcdef",
  "uploadedChunks": [0, 1, 2],
  "merged": false
}
```

`merged` 显式返回 `false`，即使未合并也会带该字段，避免严格反序列化客户端因缺键报错。

**已合并响应 `200`**

```json
{
  "success": 1,
  "fileMd5": "0123456789abcdef0123456789abcdef",
  "uploadedChunks": [0, 1, 2],
  "merged": true,
  "fileName": "0123456789abcdef0123456789abcdef.jpg",
  "filePath": "uploads/0123456789abcdef0123456789abcdef.jpg",
  "fileSize": 123456
}
```

只有 `.done` 标记存在且对应成品文件存在、大小一致时才返回 `merged: true`。

---

### 3. 合并分片 `action=merge`

**请求**

```http
POST /?action=merge&fileMd5=<32位hex>&totalChunks=3&fileName=photo.jpg&fileSize=123456
```

仅支持 POST。`fileName` 与 `fileSize` 可省略，但传了 `fileSize` 就会做一致性校验。

**成功响应 `200`**

```json
{
  "success": 1,
  "fileMd5": "0123456789abcdef0123456789abcdef",
  "fileName": "0123456789abcdef0123456789abcdef.jpg",
  "filePath": "uploads/0123456789abcdef0123456789abcdef.jpg",
  "fileSize": 123456,
  "message": "分片合并成功"
}
```

若之前已合并过，`message` 为 `"分片已合并, 无需重复合并"`；返回路径以首次落地的 `.done` 记录为准，换扩展名重传不会产生重复副本。

**业务失败响应 `200`**

```json
{
  "success": 0,
  "fileMd5": "...",
  "error": "分片不完整, 缺少 2 个分片",
  "missingChunks": [1, 2]
}
```

```json
{
  "success": 0,
  "fileMd5": "...",
  "error": "分片总大小与客户端声明不一致: 期望 123456, 实际 123000"
}
```

**并发冲突 `503`**

```json
{
  "success": 0,
  "fileMd5": "...",
  "error": "该文件正在合并中, 请稍后重试"
}
```

响应头带 `Retry-After: 5`。服务端会先等待最多约 4 秒复用对方的合并结果，等待失败才返回 `503`。

**合并流程**

1. 阶段一（持锁）：校验分片齐全、记录每个分片字节数、写入 `.merging` 声明。
2. 阶段二（锁外）：按顺序整文件拷贝；每 30 秒 `touch` `.merging` 续租，并确认声明仍归自己。
3. 阶段三（重新持锁）：确认声明 → 原子 rename 提交 → 写 `.done` → 清理分片。
4. 任一校验失败都不发布成品，分片保留，客户端可直接重试。

---

### 4. 垃圾回收 `action=gc`

**请求**

```http
GET /?action=gc
```

不需要 `fileMd5`。该接口强制触发一轮完整 GC。

**响应 `200`**

```json
{
  "success": 1,
  "message": "垃圾回收完成"
}
```

普通请求也会顺带触发 GC，但内部按小时节流；不依赖系统定时任务也能自愈。

---

## 四、存储结构与回收规则

```text
uploads/
├── <md5>.<ext>              # 合并后的成品，ext 为白名单扩展名
├── .<token>.merge           # 合并中断留下的半成品
├── chunks/
│   ├── .gc                  # GC 节流时间戳
│   ├── .gc-cursor           # 会话目录轮转游标
│   ├── .gc-file-cursor      # 成品文件轮转游标
│   ├── .trash/              # 待回收目录的回收站
│   └── <md5>/
│       ├── .lock            # 会话锁文件，内容无意义，删除会导致互斥失效
│       ├── .done            # 合并完成标记（长期保留）
│       ├── .merging         # 合并声明（含 token、at、totalChunks）
│       ├── 0.chunk          # 分片文件
│       └── .<index>.<id>.tmp# 上传中断留下的临时分片
```

关键常量（三个实现文件顶部均可修改）：

| 常量 | 默认值 | 含义 |
| --- | --- | --- |
| `MERGE_CLAIM_TTL` | 600 秒 | 合并声明有效期，超时视为合并进程已死。 |
| `ORPHAN_TTL` | 86400 秒 | 中断临时文件保留期。 |
| `PRODUCT_ORPHAN_TTL` | 86400 秒 | 无 `.done` 引用的孤儿成品保留期。 |
| `IDLE_TTL` | 86400 秒 | 空会话目录闲置回收期。 |
| `CLAIM_HEARTBEAT` | 30 秒 | 合并期间续租间隔。 |
| `GC_DIR_BUDGET` | 500 | 单轮 GC 最多处理的会话目录数，采用环形游标避免饥饿。 |

`.done` 标记不做时间过期：它一旦消失，成品会变成“无引用孤儿”被回收，等价于用户文件自动消失。

---

## 五、调用示例

### curl

```bash
MD5=0123456789abcdef0123456789abcdef

# 上传分片
curl -X POST "http://127.0.0.1:8000/?fileMd5=$MD5&chunkIndex=0&totalChunks=2" \
  -H "Content-Type: application/octet-stream" \
  --data-binary @part0.bin

# 检查进度
curl "http://127.0.0.1:8000/?action=check&fileMd5=$MD5"

# 合并
curl -X POST "http://127.0.0.1:8000/?action=merge&fileMd5=$MD5&totalChunks=2&fileName=demo.zip&fileSize=2048"
```

### PowerShell

```powershell
$md5 = '0123456789abcdef0123456789abcdef'
$base = "http://127.0.0.1:8000/?fileMd5=$md5"

Invoke-RestMethod "$base&chunkIndex=0&totalChunks=2" -Method Post `
  -Body ([IO.File]::ReadAllBytes('part0.bin')) -ContentType 'application/octet-stream'

Invoke-RestMethod "$base&action=check" -Method Get

Invoke-RestMethod "$base&action=merge&totalChunks=2&fileName=demo.zip&fileSize=2048" -Method Post -Body ''
```

### JavaScript (fetch)

```js
const md5 = '0123456789abcdef0123456789abcdef';

await fetch(`/?fileMd5=${md5}&chunkIndex=0&totalChunks=2`, {
  method: 'POST',
  headers: { 'Content-Type': 'application/octet-stream' },
  body: chunkBlob,
});

const check = await fetch(`/?action=check&fileMd5=${md5}`).then(r => r.json());

if (check.uploadedChunks.length === 2) {
  const merged = await fetch(
    `/?action=merge&fileMd5=${md5}&totalChunks=2&fileName=demo.zip&fileSize=${size}`,
    { method: 'POST' }
  ).then(r => r.json());
  console.log(merged.filePath);
}
```

---

## 六、客户端重试建议

1. 上传分片返回 `retryable: true` 时，延迟后重传该分片。
2. `merge` 返回 `503` 且带 `Retry-After: 5` 时，按该头部退避重试。
3. `check` 返回 `merged: true` 时直接结束，不再重传、不再合并。
4. `fileSize` 参与提交前校验；若客户端无法准确提供，可省略该参数。
5. 业务性失败（`200` + `success: 0`）不要按 HTTP 异常处理，应读取 `error` / `missingChunks` 字段。
