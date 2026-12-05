<?php

header('Access-Control-Allow-Origin: *');
header('Access-Control-Allow-Methods: GET, POST, OPTIONS');
header('Access-Control-Allow-Headers: Content-Type');
header('Content-Type: application/json; charset=utf-8');

/** 合并声明(.merging)的有效期(秒), 超过即视为合并进程已死, 可被回收 */
define('MERGE_CLAIM_TTL', 600);
// 注意: .done 标记不做时间过期(理由见 runGc). 标记一旦因过期消失, 成品就成了"无引用的孤儿",
// 会被孤儿成品回收当成垃圾删除, 等价于"上传的文件 N 天后自动消失"
/** 中断产生的临时文件(.merge/.*.tmp)的保留期(秒) */
define('ORPHAN_TTL', 86400);
/** 孤儿成品(uploads/<md5>.<ext>)的保留期(秒): 无任何 .done 引用且闲置超过该时长才回收 */
define('PRODUCT_ORPHAN_TTL', 86400);
/** 会话目录闲置多久后允许回收(秒) */
define('IDLE_TTL', 86400);
/** 合并心跳间隔(秒): 阶段二拷贝期间定期 touch .merging 续租, 避免长合并被误判为已死 */
define('CLAIM_HEARTBEAT', 30);
/** 单轮 GC 最多处理的会话目录数, 避免拖死触发它的那个请求 */
define('GC_DIR_BUDGET', 500);

function respond($statusCode, array $data)
{
    http_response_code($statusCode);
    echo json_encode($data, JSON_UNESCAPED_UNICODE);
    exit;
}

if ($_SERVER['REQUEST_METHOD'] === 'OPTIONS') {
    http_response_code(204);
    exit;
}

$method = $_SERVER['REQUEST_METHOD'];
if ($method !== 'GET' && $method !== 'POST') {
    header('Allow: GET, POST, OPTIONS');
    respond(405, array('success' => 0, 'error' => '仅支持 GET 和 POST 请求'));
}

$getParam = function ($name) {
    if (isset($_GET[$name])) {
        return $_GET[$name];
    }

    if (isset($_POST[$name])) {
        return $_POST[$name];
    }

    return null;
};

$chunksRoot = __DIR__ . DIRECTORY_SEPARATOR . 'uploads' . DIRECTORY_SEPARATOR . 'chunks';
// 合并后的成品目录: 位于 Web 根内, 由扩展名白名单(以及 Apache 部署时的 uploads/.htaccess)保证不会被执行
$uploadRoot = __DIR__ . DIRECTORY_SEPARATOR . 'uploads';

$action = $getParam('action');
$fileMd5 = $getParam('fileMd5');

// 回收入口: 允许 cron/运维只带 action=gc 触发(无需 fileMd5)
if ($action === 'gc') {
    runGc($chunksRoot, $uploadRoot, true);
    respond(200, array('success' => 1, 'message' => '垃圾回收完成'));
}

if (!is_string($fileMd5) || !preg_match('/\A[a-fA-F0-9]{32}\z/', $fileMd5)) {
    respond(400, array('success' => 0, 'error' => 'fileMd5 必须是 32 位十六进制字符串'));
}
$fileMd5 = strtolower($fileMd5);

// 任意请求都会顺带触发一次回收(内部按小时节流), 这样不依赖系统定时任务也能自愈
runGc($chunksRoot, $uploadRoot, false);

$sessionDir = $chunksRoot . DIRECTORY_SEPARATOR . $fileMd5;
if (!is_dir($sessionDir) && !mkdir($sessionDir, 0755, true) && !is_dir($sessionDir)) {
    respond(500, array('success' => 0, 'error' => '无法创建分片存储目录'));
}

$lockPath = $sessionDir . DIRECTORY_SEPARATOR . '.lock';
$lock = fopen($lockPath, 'c');
// GC 可能刚好回收了这个空会话目录(rename 到回收站的窗口内), 重建一次保证锁的基准文件始终存在
if ($lock === false && !is_dir($sessionDir)) {
    @mkdir($sessionDir, 0755, true);
    $lock = fopen($lockPath, 'c');
}
if ($lock === false || !flock($lock, LOCK_EX)) {
    respond(500, array('success' => false, 'error' => '无法锁定分片存储目录'));
}

if ($action === 'check') {
    $uploadedChunks = array();
    foreach ((array) glob($sessionDir . DIRECTORY_SEPARATOR . '*.chunk') as $chunkPath) {
        $chunkIndex = basename($chunkPath, '.chunk');
        if (preg_match('/\A(?:0|[1-9][0-9]*)\z/', $chunkIndex)) {
            $uploadedChunks[] = (int) $chunkIndex;
        }
    }
    sort($uploadedChunks, SORT_NUMERIC);

    // 已合并过(上次响应丢失/重复选择同一文件): 直接返回最终结果, 客户端无需重传与重新合并
    $doneMarker = readMergeMarker($sessionDir);
    if ($doneMarker !== null) {
        $doneFinalPath = $uploadRoot . DIRECTORY_SEPARATOR . $doneMarker['fileName'];
        // 与 merge 分支保持同样的判定条件: 成品被外部截断/替换时不能把错误的 fileSize 报给客户端
        if (is_file($doneFinalPath) && (int) filesize($doneFinalPath) === (int) $doneMarker['fileSize']) {
            flock($lock, LOCK_UN);
            fclose($lock);
            respond(200, array(
                'success' => 1,
                'fileMd5' => $fileMd5,
                'uploadedChunks' => $uploadedChunks,
                'merged' => true,
                'fileName' => $doneMarker['fileName'],
                'filePath' => 'uploads/' . $doneMarker['fileName'],
                'fileSize' => (int) $doneMarker['fileSize']
            ));
        }
    }

    flock($lock, LOCK_UN);
    fclose($lock);
    // merged 显式返回 false: 让这个布尔值不必靠"字段缺失"来表达. 若只在已合并时带该字段,
    // 严格的第三方客户端(无默认值反序列化)会因缺键报错; 本项目的 ChunkInfo 字段全带默认值,
    // 且转换器 ignoreUnknownKeys=true, 所以对现有客户端是 no-op(行为与之前完全一致)
    respond(200, array(
        'success' => 1,
        'fileMd5' => $fileMd5,
        'uploadedChunks' => $uploadedChunks,
        'merged' => false
    ));
}

if ($action === 'merge') {
    if ($method !== 'POST') {
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(405, array('success' => 0, 'error' => '分片合并仅支持 POST 请求'));
    }

    $totalChunks = $getParam('totalChunks');
    $totalChunks = is_string($totalChunks) || is_int($totalChunks) ? filter_var($totalChunks, FILTER_VALIDATE_INT) : false;
    if ($totalChunks === false || $totalChunks < 1) {
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(400, array('success' => 0, 'error' => 'totalChunks 参数无效'));
    }
    // 上限必须有: 否则 totalChunks 可以取到 PHP_INT_MAX, 在持锁状态下做几乎无限次 is_file 卡死 worker
    $maxTotalChunks = 20000;
    if ($totalChunks > $maxTotalChunks) {
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(400, array('success' => 0, 'error' => 'totalChunks 超出上限 ' . $maxTotalChunks));
    }

    // 客户端的原始文件名只用于推导白名单扩展名与展示, 落盘路径由 fileMd5 决定(保证幂等).
    // 最终扩展名要等阶段二把完整文件拷出来才能嗅探真实类型(见 buildMergedFileName), 这里只保留原始名
    $originalName = $getParam('fileName');
    $originalName = is_string($originalName) ? basename(str_replace('\\', '/', $originalName)) : '';

    // 客户端声明的文件大小, 用于提交前校验, 避免把残缺的合并结果发布出去
    $expectedSize = $getParam('fileSize');
    $expectedSize = is_string($expectedSize) || is_int($expectedSize) ? filter_var($expectedSize, FILTER_VALIDATE_INT) : false;

    if (!is_dir($uploadRoot) && !mkdir($uploadRoot, 0755, true) && !is_dir($uploadRoot)) {
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(500, array('success' => 0, 'error' => '无法创建上传目录'));
    }

    // 幂等只认内容(fileMd5), 不认本次传入的文件名: 同一内容无论叫什么名字上传, 都返回首次合并的那份文件.
    // 若这里再比对 $finalName, 同一文件换扩展名重传就会生成第二份内容完全相同的完整副本(白白多占一倍空间)
    $doneMarker = readMergeMarker($sessionDir);
    if ($doneMarker !== null) {
        $doneFinalPath = $uploadRoot . DIRECTORY_SEPARATOR . $doneMarker['fileName'];
        if (is_file($doneFinalPath)
            && (int) filesize($doneFinalPath) === (int) $doneMarker['fileSize']) {
            flock($lock, LOCK_UN);
            fclose($lock);
            respond(200, array(
                'success' => 1,
                'fileMd5' => $fileMd5,
                'fileName' => $doneMarker['fileName'],
                'filePath' => 'uploads/' . $doneMarker['fileName'],
                'fileSize' => (int) $doneMarker['fileSize'],
                'message' => '分片已合并, 无需重复合并'
            ));
        }
    }

    // 合并耗时随文件增大, 可能超过 php.ini 的 max_execution_time; 客户端超时断开也不应中断写盘
    set_time_limit(0);
    ignore_user_abort(true);

    // 别的请求正在合并同一文件: 两边都在拷贝/提交会互相覆盖.
    // 这里必须先把锁放掉再等待 —— 持锁等待会把正在提交的那一方挡死(它拿不到锁就无法写 .done)
    $claim = readMergeClaim($sessionDir);
    if ($claim !== null && claimAge($sessionDir, $claim) < MERGE_CLAIM_TTL) {
        flock($lock, LOCK_UN);
        fclose($lock);
        $merged = waitMergedResult($sessionDir, $uploadRoot, $fileMd5);
        if ($merged !== null) {
            respond(200, $merged);
        }
        header('Retry-After: 5');
        // 503 而不是 409: 400..499 会被客户端转换器直接抛异常且不重试, 5xx 才会走它的退避重试
        respond(503, array('success' => 0, 'fileMd5' => $fileMd5, 'error' => '该文件正在合并中, 请稍后重试'));
    }

    // 阶段一(持锁): 只做"校验分片齐全 + 记录每个分片字节数 + 抢合并声明",
    // 整文件拷贝是最耗时的一步, 放到锁外执行, 避免大文件合并期间长期占住 flock 让同 fileMd5 的上传/检查全部排队
    $chunkSizes = array();
    $missingChunks = array();
    for ($i = 0; $i < $totalChunks; $i++) {
        $snapshotChunkPath = $sessionDir . DIRECTORY_SEPARATOR . $i . '.chunk';
        $snapshotChunkSize = is_file($snapshotChunkPath) ? @filesize($snapshotChunkPath) : false;
        if ($snapshotChunkSize === false || $snapshotChunkSize <= 0) {
            // 回包里的缺片列表截断, 避免超大数组打爆响应
            if (count($missingChunks) < 100) {
                $missingChunks[] = $i;
            }
            continue;
        }
        $chunkSizes[$i] = $snapshotChunkSize;
    }
    if (!empty($missingChunks)) {
        // 迟到/过期的合并声明会设一个 10 分钟的窗口, 让所有 merge 都拿到 503, 这里确认已过期就直接清掉
        if ($claim !== null) {
            @unlink($sessionDir . DIRECTORY_SEPARATOR . '.merging');
        }
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(200, array(
            'success' => 0,
            'fileMd5' => $fileMd5,
            'error' => '分片不完整, 缺少 ' . count($missingChunks) . ' 个分片',
            'missingChunks' => $missingChunks
        ));
    }
    $snapshotBytes = array_sum($chunkSizes);
    // 提交前校验大小(第一道): 分片总大小已经对不上, 连临时文件都不用建
    if ($expectedSize !== false && $snapshotBytes !== $expectedSize) {
        if ($claim !== null) {
            @unlink($sessionDir . DIRECTORY_SEPARATOR . '.merging');
        }
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(200, array(
            'success' => 0,
            'fileMd5' => $fileMd5,
            'error' => '分片总大小与客户端声明不一致: 期望 ' . $expectedSize . ', 实际 ' . $snapshotBytes
        ));
    }

    $claimToken = $fileMd5 . '-' . uniqid('', true) . '-' . mt_rand(1000, 9999);
    writeAtomically($sessionDir . DIRECTORY_SEPARATOR . '.merging', json_encode(array(
        'token' => $claimToken,
        'at' => time(),
        'totalChunks' => $totalChunks
    )));

    flock($lock, LOCK_UN);
    fclose($lock);

    // 阶段二(锁外): 整文件拷贝
    $tempFinalPath = $uploadRoot . DIRECTORY_SEPARATOR . '.' . $claimToken . '.merge';
    $writtenBytes = 0;
    $copyError = null;
    $lastBeat = time();
    $finalFile = @fopen($tempFinalPath, 'xb');
    if ($finalFile === false) {
        $copyError = '无法创建合并文件';
    } else {
        foreach ($chunkSizes as $chunkIndex => $chunkSize) {
            $copyChunkPath = $sessionDir . DIRECTORY_SEPARATOR . $chunkIndex . '.chunk';
            $copyChunkFile = @fopen($copyChunkPath, 'rb');
            if ($copyChunkFile === false) {
                $copyError = '读取分片 ' . $chunkIndex . ' 失败, 请重试';
                break;
            }
            $copied = stream_copy_to_stream($copyChunkFile, $finalFile);
            fclose($copyChunkFile);
            // 拷贝期间分片被并发上传替换/截断: 字节数会与快照不一致, 本次结果作废而不是把脏数据发布出去
            if ($copied === false || $copied !== $chunkSize) {
                $copyError = '分片 ' . $chunkIndex . ' 在合并过程中被修改, 请重试';
                break;
            }
            $writtenBytes += $copied;

            // 心跳续租: 声明不续期的话, 超过 MERGE_CLAIM_TTL 的长合并会被自己人(GC/重试请求)判成已死.
            // 顺带确认声明还归自己, 被抢就立刻退出, 不要白拷剩下的数据
            if (time() - $lastBeat >= CLAIM_HEARTBEAT) {
                $beatClaim = readMergeClaim($sessionDir);
                if ($beatClaim === null || $beatClaim['token'] !== $claimToken) {
                    $copyError = '合并声明已被回收, 请重试';
                    break;
                }
                @touch($sessionDir . DIRECTORY_SEPARATOR . '.merging');
                $lastBeat = time();
            }
        }
        fclose($finalFile);
    }

    if ($copyError !== null) {
        @unlink($tempFinalPath);
        abandonClaim($sessionDir, $lockPath, $claimToken, $totalChunks);
        respond(500, array('success' => 0, 'fileMd5' => $fileMd5, 'error' => $copyError));
    }


    // 阶段三(重新持锁): 确认声明仍归自己 → 提交(rename) → 写 .done → 清分片
    $lock = @fopen($lockPath, 'c');
    if ($lock === false || !flock($lock, LOCK_EX)) {
        @unlink($tempFinalPath);
        abandonClaim($sessionDir, $lockPath, $claimToken, $totalChunks);
        respond(500, array('success' => 0, 'fileMd5' => $fileMd5, 'error' => '无法锁定分片存储目录'));
    }

    $claim = readMergeClaim($sessionDir);
    if ($claim === null || $claim['token'] !== $claimToken) {
        // 声明已被回收或被新的合并覆盖: 本次结果不能提交, 否则会和新的一轮合并互相覆盖
        @unlink($tempFinalPath);
        flock($lock, LOCK_UN);
        fclose($lock);
        header('Retry-After: 5');
        respond(503, array('success' => 0, 'fileMd5' => $fileMd5, 'error' => '合并期间状态已变化, 请重试'));
    }

    // 期间别的请求已经合并完成(客户端重试打到另一个 worker): 直接复用结果.
    // 同样只校验成品是否在线, 不比对文件名 —— 对方用的扩展名可能与本次不同, 但内容一致, 以先落地的为准
    $doneMarker = readMergeMarker($sessionDir);
    if ($doneMarker !== null) {
        $doneFinalPath = $uploadRoot . DIRECTORY_SEPARATOR . $doneMarker['fileName'];
        if (is_file($doneFinalPath)
            && (int) filesize($doneFinalPath) === (int) $doneMarker['fileSize']) {
            @unlink($tempFinalPath);
            releaseMergeClaim($sessionDir, $claimToken);
            flock($lock, LOCK_UN);
            fclose($lock);
            respond(200, array(
                'success' => 1,
                'fileMd5' => $fileMd5,
                'fileName' => $doneMarker['fileName'],
                'filePath' => 'uploads/' . $doneMarker['fileName'],
                'fileSize' => (int) $doneMarker['fileSize'],
                'message' => '分片已合并, 无需重复合并'
            ));
        }
    }

    // 业务性失败统一返回 200 + success:false: 4xx 会被客户端转换器直接抛异常, 丢掉 error/missingChunks 等结构化字段
    if ($writtenBytes <= 0) {
        @unlink($tempFinalPath);
        releaseMergeClaim($sessionDir, $claimToken);
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(200, array('success' => 0, 'fileMd5' => $fileMd5, 'error' => '合并结果为空'));
    }
    // 提交前校验大小(第二道): 拷贝结果与客户端声明不符时不发布任何文件, 分片仍在, 客户端可直接重试
    if ($expectedSize !== false && $writtenBytes !== $expectedSize) {
        @unlink($tempFinalPath);
        releaseMergeClaim($sessionDir, $claimToken);
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(200, array(
            'success' => 0,
            'fileMd5' => $fileMd5,
            'error' => '合并后大小与客户端声明不一致: 期望 ' . $expectedSize . ', 实际 ' . $writtenBytes
        ));
    }

    // 所有校验都过了才定名: 失败的合并没必要白跑一次 libmagic.
    // 又必须早于 rename, 因为成品名在 rename 那一刻就固化了
    $finalName = buildMergedFileName($fileMd5, $originalName, $tempFinalPath);
    $finalPath = $uploadRoot . DIRECTORY_SEPARATOR . $finalName;

    // rename 直接覆盖成品: POSIX 原子替换, Windows 走 MoveFileEx(REPLACE_EXISTING).
    // 不要先 unlink 老成品 —— 一旦 unlink 成功而 rename 失败, 线上文件就直接消失了
    $committed = @rename($tempFinalPath, $finalPath);
    if (!$committed && is_file($finalPath)) {
        @unlink($finalPath);
        $committed = @rename($tempFinalPath, $finalPath);
    }
    if (!$committed) {
        // 保留临时文件交给 GC 的 24h 规则, 删掉反而可能丢掉唯一一份完整结果
        releaseMergeClaim($sessionDir, $claimToken);
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(500, array('success' => 0, 'fileMd5' => $fileMd5, 'error' => '保存合并文件失败'));
    }

    // filesize 会命中 PHP 的 stat 缓存(上面的 is_file 已经把该路径写进缓存, rename 并不会清理它),
    // 不清缓存可能拿到旧文件大小甚至 0, 而客户端会用 fileSize 做一致性校验
    clearstatcache();
    $statSize = @filesize($finalPath);
    $mergedSize = $statSize === false ? $writtenBytes : (int) $statSize;

    // 幂等标记必须在删分片之前落盘: 一旦标记写失败, 分片还在, 下一次 merge 能重新合并自愈;
    // 反过来(先删分片再写标记)一旦标记丢失, 客户端只能整包重传
    $doneWritten = writeAtomically($sessionDir . DIRECTORY_SEPARATOR . '.done', json_encode(array(
        'fileName' => $finalName,
        'fileSize' => $mergedSize,
        'originalName' => $originalName,
        'totalChunks' => $totalChunks,
        'mergedAt' => time()
    )));
    if ($doneWritten) {
        // 清理必须在持锁期间完成: 放到解锁之后会删掉并发请求刚落盘的分片
        foreach ((array) glob($sessionDir . DIRECTORY_SEPARATOR . '*.chunk') as $mergedChunkPath) {
            @unlink($mergedChunkPath);
        }
        foreach ((array) glob($sessionDir . DIRECTORY_SEPARATOR . '.*.tmp') as $abortedChunkPath) {
            @unlink($abortedChunkPath);
        }
    }
    @unlink($sessionDir . DIRECTORY_SEPARATOR . '.merging');

    flock($lock, LOCK_UN);
    fclose($lock);

    if (!$doneWritten) {
        // 成品已经 rename 上线, 但幂等标记没落盘: 分片还留着(上面只在写成功时才清),
        // 必须让客户端退避重试重新走一遍 merge; 否则这个成品永远没有 .done 引用, 会被孤儿成品回收删掉
        header('Retry-After: 5');
        respond(503, array(
            'success' => 0,
            'fileMd5' => $fileMd5,
            'error' => '合并标记写入失败, 请重试'
        ));
    }

    respond(200, array(
        'success' => 1,
        'fileMd5' => $fileMd5,
        'fileName' => $finalName,
        'filePath' => 'uploads/' . $finalName,
        'fileSize' => $mergedSize,
        'message' => '分片合并成功'
    ));
}

if ($method !== 'POST') {
    flock($lock, LOCK_UN);
    fclose($lock);
    respond(405, array('success' => 0, 'error' => '分片上传仅支持 POST 请求'));
}

$chunkIndex = $getParam('chunkIndex');
$totalChunks = $getParam('totalChunks');
$chunkIndex = is_string($chunkIndex) || is_int($chunkIndex) ? filter_var($chunkIndex, FILTER_VALIDATE_INT) : false;
$totalChunks = is_string($totalChunks) || is_int($totalChunks) ? filter_var($totalChunks, FILTER_VALIDATE_INT) : false;
if ($chunkIndex === false || $chunkIndex < 0 || $totalChunks === false || $totalChunks < 1 || $chunkIndex >= $totalChunks) {
    flock($lock, LOCK_UN);
    fclose($lock);
    respond(400, array('success' => 0, 'error' => 'chunkIndex 或 totalChunks 参数无效'));
}

if (isset($_FILES['file'])) {
    if ($_FILES['file']['error'] !== UPLOAD_ERR_OK || !is_uploaded_file($_FILES['file']['tmp_name'])) {
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(400, array('success' => 0, 'error' => '接收分片文件失败'));
    }
    $source = fopen($_FILES['file']['tmp_name'], 'rb');
} else {
    $source = fopen('php://input', 'rb');
}

if ($source === false) {
    flock($lock, LOCK_UN);
    fclose($lock);
    respond(400, array('success' => 0, 'error' => '无法读取分片内容'));
}

$tempPath = $sessionDir . DIRECTORY_SEPARATOR . '.' . $chunkIndex . '.' . uniqid('', true) . '.tmp';
$destination = fopen($tempPath, 'xb');
$copiedBytes = $destination === false ? false : stream_copy_to_stream($source, $destination);
if (is_resource($source)) {
    fclose($source);
}
if (is_resource($destination)) {
    fclose($destination);
}

if ($copiedBytes === false) {
    if (is_file($tempPath)) {
        unlink($tempPath);
    }
    flock($lock, LOCK_UN);
    fclose($lock);
    respond(500, array('success' => 0, 'error' => '保存分片失败'));
}

// 已合并完成后再来的分片: 同一 fileMd5 的内容不可能变化, 只可能是响应丢失后的重传.
// 这里必须忽略(不写盘、更不能删 .done) —— 删掉标记会让 check 既不返回 merged 又没有分片, 客户端只能整包重传
$doneMarker = readMergeMarker($sessionDir);
if ($doneMarker !== null && isset($doneMarker['totalChunks'])) {
    $doneFinalPath = $uploadRoot . DIRECTORY_SEPARATOR . $doneMarker['fileName'];
    if (is_file($doneFinalPath)
        && (int) filesize($doneFinalPath) === (int) $doneMarker['fileSize']
        && $chunkIndex < (int) $doneMarker['totalChunks']) {
        @unlink($tempPath);
        flock($lock, LOCK_UN);
        fclose($lock);
        respond(200, array(
            'success' => 1,
            'fileMd5' => $fileMd5,
            'chunkIndex' => $chunkIndex,
            'totalChunks' => $totalChunks,
            'ignored' => true,
            'message' => '该文件已合并, 忽略重复分片'
        ));
    }
}

$chunkPath = $sessionDir . DIRECTORY_SEPARATOR . $chunkIndex . '.chunk';
// rename 直接覆盖老分片: POSIX 上是原子替换, Windows 上走 MoveFileEx(REPLACE_EXISTING).
// 不要先 unlink —— 合并正在读该分片时 unlink 在 Windows 上必然失败, 会让上传方白拿一个 500;
// 而"unlink 成功 + rename 失败"还会丢掉旧分片
$placed = false;
for ($try = 0; $try < 3 && !$placed; $try++) {
    if (@rename($tempPath, $chunkPath)) {
        $placed = true;
    } else {
        usleep(150000);
    }
}
if (!$placed) {
    @unlink($tempPath);
    flock($lock, LOCK_UN);
    fclose($lock);
    // 业务性失败返回 200: 客户端 uploadChunk 会按 success:false 重试该分片, 500 只会多一层无意义包装
    respond(200, array(
        'success' => 1,
        'fileMd5' => $fileMd5,
        'chunkIndex' => $chunkIndex,
        'totalChunks' => $totalChunks,
        'retryable' => true,
        'error' => '分片正被合并占用, 请重试'
    ));
}

// 有新分片落盘说明内容可能变化, 作废合并标记, 让下一次 merge 真正重新合并而不是返回过期结果
@unlink($sessionDir . DIRECTORY_SEPARATOR . '.done');

flock($lock, LOCK_UN);
fclose($lock);
respond(200, array(
    'success' => 1,
    'fileMd5' => $fileMd5,
    'chunkIndex' => $chunkIndex,
    'totalChunks' => $totalChunks,
    'message' => '分片上传成功'
));

/**
 * 读取合并完成标记
 *
 * 标记文件(.done)长期保留在分片会话目录内, 它让 merge 具备真正的幂等性:
 * 标记与成品文件同时存在时直接返回上次的结果, 不再依赖"分片目录已被删除"这种副作用
 */
function readMergeMarker($sessionDir) {
    $donePath = $sessionDir . DIRECTORY_SEPARATOR . '.done';
    if (!is_file($donePath)) {
        return null;
    }
    $data = json_decode((string) @file_get_contents($donePath), true);
    if (!is_array($data) || empty($data['fileName']) || !isset($data['fileSize'])) {
        return null;
    }
    return $data;
}

/**
 * 读取合并完成标记(三态), 仅供 GC 使用
 *
 * 返回 array=有效标记 / null=确实没有标记文件(可当作无引用) / false=标记存在但读不出或内容损坏
 * 必须区分后两者: GC 把"读不出"也当成"无引用"就会删成品, 而文件被 AV 短暂独占、JSON 写坏、
 * 甚至 .done 被当成目录, 都会让读取失败 —— 删错就是用户已上传的文件永久消失且没有回收站
 */
function readMergeMarkerState($sessionDir) {
    $donePath = $sessionDir . DIRECTORY_SEPARATOR . '.done';
    if (!file_exists($donePath)) {
        return null;
    }
    $raw = @file_get_contents($donePath);
    if ($raw === false || $raw === '') {
        return false;
    }
    $data = json_decode($raw, true);
    if (!is_array($data) || empty($data['fileName']) || !isset($data['fileSize'])) {
        return false;
    }
    return $data;
}

/** 读取合并声明(.merging): 记录哪个请求正在把分片拷贝成成品, 用于让并发 merge 提前退出 */
function readMergeClaim($sessionDir) {
    $claimPath = $sessionDir . DIRECTORY_SEPARATOR . '.merging';
    if (!is_file($claimPath)) {
        return null;
    }
    $data = json_decode((string) @file_get_contents($claimPath), true);
    if (!is_array($data) || empty($data['token']) || !isset($data['at'])) {
        return null;
    }
    return $data;
}

/**
 * 计算合并声明的年龄(秒)
 *
 * 取 JSON 里的 at 与文件 mtime 的较大者: 阶段二会周期性 touch 续租(只改 mtime, 不改内容),
 * 这样"正在拷贝的大文件"不会被误判成已死进程
 */
function claimAge($sessionDir, array $claim) {
    $at = (int) $claim['at'];
    $mtime = @filemtime($sessionDir . DIRECTORY_SEPARATOR . '.merging');
    if ($mtime !== false && $mtime > $at) {
        $at = $mtime;
    }
    $age = time() - $at;
    return $age > 0 ? $age : 0;
}

/** 释放合并声明: 只删自己创建的那个(token 匹配), 避免误删别的请求新建的声明 */
function releaseMergeClaim($sessionDir, $token) {
    $claim = readMergeClaim($sessionDir);
    if ($claim !== null && isset($claim['token']) && $claim['token'] === $token) {
        @unlink($sessionDir . DIRECTORY_SEPARATOR . '.merging');
    }
}

/**
 * 放弃合并声明(拷贝失败/抢锁失败的收尾)
 *
 * 正常路径是重新抢会话锁再删声明; 抢不到也必须让声明立刻失效, 否则该 fileMd5 在 MERGE_CLAIM_TTL
 * 之内所有 merge 都会拿到 503. 兜底做法: 仅当声明仍属于自己时把 at 置 0 并把 mtime 改旧(claimAge 取二者较大值)
 */
function abandonClaim($sessionDir, $lockPath, $token, $totalChunks) {
    for ($try = 0; $try < 5; $try++) {
        $handle = @fopen($lockPath, 'c');
        if ($handle !== false) {
            if (flock($handle, LOCK_EX | LOCK_NB)) {
                releaseMergeClaim($sessionDir, $token);
                flock($handle, LOCK_UN);
                fclose($handle);
                return;
            }
            fclose($handle);
        }
        usleep(200000);
    }
    $claimPath = $sessionDir . DIRECTORY_SEPARATOR . '.merging';
    $claim = readMergeClaim($sessionDir);
    if ($claim !== null && isset($claim['token']) && $claim['token'] === $token) {
        @file_put_contents($claimPath, json_encode(array(
            'token' => $token,
            'at' => 0,
            'totalChunks' => $totalChunks
        )));
        @touch($claimPath, time() - MERGE_CLAIM_TTL - 1);
    }
}

/**
 * 等对方把 .done 落地
 *
 * 并发 merge 时先给正在拷贝的一方一点时间: 命中就直接复用结果, 避免"服务端其实成功了, 客户端却看到失败".
 * 判定只认内容: 对方的扩展名可能与本次不同, 只要 .done 里的成品在线就复用它的路径.
 * 调用方必须已经释放会话锁, 否则会把正在提交的一方挡死
 */
function waitMergedResult($sessionDir, $uploadRoot, $fileMd5, $times = 8) {
    for ($i = 0; $i < $times; $i++) {
        usleep(500000);
        clearstatcache();
        $done = readMergeMarker($sessionDir);
        if ($done !== null) {
            $doneFinalPath = $uploadRoot . DIRECTORY_SEPARATOR . $done['fileName'];
            if (is_file($doneFinalPath)
                && (int) filesize($doneFinalPath) === (int) $done['fileSize']) {
                return array(
                    'success' => 1,
                    'fileMd5' => $fileMd5,
                    'fileName' => $done['fileName'],
                    'filePath' => 'uploads/' . $done['fileName'],
                    'fileSize' => (int) $done['fileSize'],
                    'message' => '分片已合并, 无需重复合并'
                );
            }
        }
        // 声明消失说明对方已经放弃, 不用再空等
        if (readMergeClaim($sessionDir) === null) {
            return null;
        }
    }
    return null;
}

/** 原子写文件(临时文件 + rename), 避免并发读到半截 JSON */
function writeAtomically($path, $content) {
    $tempPath = $path . '.' . uniqid('', true) . '.tmp';
    if (@file_put_contents($tempPath, $content) === false) {
        return false;
    }
    if (@rename($tempPath, $path)) {
        return true;
    }
    // Windows: 目标被短暂占用时 rename 会失败, 退一步先删再改名
    if (@unlink($path) && @rename($tempPath, $path)) {
        return true;
    }
    @unlink($tempPath);
    return false;
}

/**
 * 定期垃圾回收
 *
 * 需要清理的四类垃圾:
 * 1. uploads/.*.merge: 合并被打断(php fatal / 客户端 abort)留下的半成品
 * 2. chunks/<md5>/.*.tmp: 分片上传中途失败留下的临时文件
 * 3. 会话目录: 无 .done 且无分片数据, 闲置超过 IDLE_TTL 后回收(.done 不做时间过期, 与成品同生命周期)
 * 4. uploads/<md5>.<ext>: 没有任何 .done 引用的孤儿成品(典型来源: 同一文件换了扩展名重传)
 *
 * 所有读判断与删除都在会话锁内完成(非阻塞抢锁, 抢不到就整目录跳过):
 * merge/upload 对 .merging/.done 的写都在锁内, GC 若在锁外读判断再删, 会删掉别人刚写进去的新状态
 */
function runGc($chunksRoot, $uploadRoot, $force = false) {
    $throttlePath = $chunksRoot . DIRECTORY_SEPARATOR . '.gc';
    if (!$force) {
        $lastGc = @filemtime($throttlePath);
        if ($lastGc !== false && $lastGc > time() - 3600) {
            return;
        }
    }
    if (!is_dir($chunksRoot) && !@mkdir($chunksRoot, 0755, true) && !is_dir($chunksRoot)) {
        return;
    }
    @touch($throttlePath);

    // GC 是纯后台任务: 不能因为会话目录多就撞上 php.ini 的 max_execution_time, 把触发它的那个请求变成 500
    @set_time_limit(0);
    ignore_user_abort(true);

    $now = time();
    $trashRoot = $chunksRoot . DIRECTORY_SEPARATOR . '.trash';
    if (!is_dir($trashRoot) && !@mkdir($trashRoot, 0755, true) && !is_dir($trashRoot)) {
        return;
    }

    // 0. 上次搬进回收站但没删干净的目录(通常是有请求还拿着句柄)
    foreach ((array) glob($trashRoot . DIRECTORY_SEPARATOR . '*', GLOB_ONLYDIR) as $staleDir) {
        $staleTime = @filemtime($staleDir);
        if ($staleTime === false || $staleTime > $now - 3600) {
            continue;
        }
        foreach ((array) glob($staleDir . DIRECTORY_SEPARATOR . '.*') as $staleFile) {
            if (is_file($staleFile)) {
                @unlink($staleFile);
            }
        }
        @rmdir($staleDir);
    }

    // 1. 半成品的合并临时文件
    foreach ((array) glob($uploadRoot . DIRECTORY_SEPARATOR . '.*.merge') as $orphanMergePath) {
        $orphanMergeTime = @filemtime($orphanMergePath);
        if ($orphanMergeTime !== false && $orphanMergeTime < $now - ORPHAN_TTL) {
            @unlink($orphanMergePath);
        }
    }

    // 1.5 孤儿成品: uploads/<md5>.<ext>(历史成品为 <md5>@<ext>) 没有任何会话目录的 .done 引用它. merge 已改为"命中 .done 即复用首次
    //     路径", 所以正常重传不会产生副本; 剩下的来源只有 .done 丢失(新分片落盘/写失败)后以另一扩展名再次合并.
    //     删除必须与 merge 的提交互斥 —— merge 是在 chunks/<md5>/.lock 内做
    //     rename 覆盖, 这里也在同一把锁内 unlink; 否则"刚 rename 上线的新成品"会被这一轮判定成旧文件删掉.
    //     成品只增不减(标记与成品同生命周期), 所以同样要环形轮转, 否则超出 budget 的成品永远检查不到
    $productNames = array();
    foreach ((array) glob($uploadRoot . DIRECTORY_SEPARATOR . '*') as $productCandidate) {
        if (!is_file($productCandidate)) {
            continue;
        }
        // 收集阶段就按"成品形状"预过滤: 否则人工放进来的文件会占掉 budget 和环形游标的位置,
        // uploads 里文件一多, 真正的孤儿成品就长期轮不到
        if (!preg_match('/\A[a-f0-9]{32}[@.][a-z0-9]{1,10}\z/', basename($productCandidate))) {
            continue;
        }
        $productNames[] = basename($productCandidate);
    }
    sort($productNames, SORT_STRING);
    $productTotal = count($productNames);
    $productCursorPath = $chunksRoot . DIRECTORY_SEPARATOR . '.gc-file-cursor';
    $productStart = 0;
    $productCursor = (string) @file_get_contents($productCursorPath);
    if ($productTotal > 0 && $productCursor !== '') {
        $productCursorPos = array_search($productCursor, $productNames, true);
        if ($productCursorPos !== false) {
            $productStart = ($productCursorPos + 1) % $productTotal;
        }
    }
    $fileBudget = GC_DIR_BUDGET;
    foreach (array_keys($productNames) as $productOrder) {
        if (--$fileBudget < 0) {
            break;
        }
        $productRotation = ($productOrder + $productStart) % $productTotal;
        $productName = $productNames[$productRotation];
        @file_put_contents($productCursorPath, $productName);   // 先推进游标: 中途 fatal 也不会卡住同一批
        $orphanProductPath = $uploadRoot . DIRECTORY_SEPARATOR . $productName;
        // 只认识本文件生成的 <32位hex>.<白名单扩展名>(或改造前的 <32位hex>@<白名单扩展名>), 人工放进 uploads 的文件一律不碰.
        // 新命名和人工文件形状一样, 不能再用 '*.后缀' 过滤, 只能匹配完整 32 位 hex 前缀才认
        if (!preg_match('/\A([a-f0-9]{32})[@.][a-z0-9]{1,10}\z/', $productName, $productMatched)) {
            continue;
        }
        $productTime = @filemtime($orphanProductPath);
        if ($productTime === false || $productTime > $now - PRODUCT_ORPHAN_TTL) {
            continue;   // 刚生成的成品不动
        }

        // 归属证据: 真实上传/合并必定创建过 chunks/<md5>. 目录不存在说明这个文件不是本服务的产物
        // (人工用 md5 命名的文件完全可能长这样), 既不能删, 更不能为它凭空建目录 ——
        // 一旦建了目录, 就等于把"有没有会话目录"这道护栏自己拆掉, 任何 <md5>.<后缀> 文件都能自证为孤儿成品
        $productSessionDir = $chunksRoot . DIRECTORY_SEPARATOR . $productMatched[1];
        if (!is_dir($productSessionDir)) {
            continue;
        }
        $productLock = @fopen($productSessionDir . DIRECTORY_SEPARATOR . '.lock', 'c');
        if ($productLock === false) {
            continue;
        }
        if (!flock($productLock, LOCK_EX | LOCK_NB)) {
            fclose($productLock);
            continue;   // 有请求(含合并提交)正在使用这个会话, 本轮跳过
        }

        // 锁内重新判定: 期间可能刚合并完成/正在合并/标记被更新
        clearstatcache();
        $productClaim = readMergeClaim($productSessionDir);
        $productMerging = $productClaim !== null
            && claimAge($productSessionDir, $productClaim) < MERGE_CLAIM_TTL;
        // 三态读取: null=确实没有标记(可回收), false=标记存在但坏了/读不出(引用不明确, 必须保留)
        $productDoneState = readMergeMarkerState($productSessionDir);
        $productReferenced = is_array($productDoneState)
            && $productDoneState['fileName'] === $productName;
        // 只有"标记指向的替代成品确实已在线(存在且大小一致)"才算被取代;
        // 标记指向的文件不存在时(被外部删掉/备份还原过程中)保留旧成品, 它可能是仅剩的副本
        $productReplaced = false;
        if (is_array($productDoneState) && !$productReferenced) {
            $replacedProductPath = $uploadRoot . DIRECTORY_SEPARATOR . $productDoneState['fileName'];
            $productReplaced = is_file($replacedProductPath)
                && (int) @filesize($replacedProductPath) === (int) $productDoneState['fileSize'];
        }
        $productTime = @filemtime($orphanProductPath);
        $productRemovable = !$productMerging
            && !$productReferenced
            && ($productDoneState === null || $productReplaced)
            && $productTime !== false
            && $productTime <= $now - PRODUCT_ORPHAN_TTL;
        if ($productRemovable) {
            @unlink($orphanProductPath);
        }
        flock($productLock, LOCK_UN);
        fclose($productLock);
        // 这里绝不删 .lock: 删锁文件会让同 fileMd5 的新请求 flock 到不同 inode, 互斥失效
    }

    // 2/3. 逐个会话目录
    // 必须环形轮转取样: glob 一次返回全部目录且顺序稳定, 若每轮都从排序后的第一个开始处理固定 budget 个,
    // 超出 budget 的部分永远轮不到; 而 .done 永不过期让目录数单调增长, 这种饥饿是必然发生的
    $sessionNames = array();
    foreach ((array) glob($chunksRoot . DIRECTORY_SEPARATOR . '*', GLOB_ONLYDIR) as $sessionCandidate) {
        $sessionCandidateName = basename($sessionCandidate);
        if (preg_match('/\A[a-f0-9]{32}\z/', $sessionCandidateName)) {
            $sessionNames[] = $sessionCandidateName;
        }
    }
    sort($sessionNames, SORT_STRING);
    $sessionTotal = count($sessionNames);
    $sessionCursorPath = $chunksRoot . DIRECTORY_SEPARATOR . '.gc-cursor';
    $sessionStart = 0;
    $sessionCursor = (string) @file_get_contents($sessionCursorPath);
    if ($sessionTotal > 0 && $sessionCursor !== '') {
        $sessionCursorPos = array_search($sessionCursor, $sessionNames, true);
        if ($sessionCursorPos !== false) {
            $sessionStart = ($sessionCursorPos + 1) % $sessionTotal;
        }
    }
    $budget = GC_DIR_BUDGET;
    foreach (array_keys($sessionNames) as $sessionOrder) {
        if (--$budget < 0) {
            break;
        }
        $sessionRotation = ($sessionOrder + $sessionStart) % $sessionTotal;
        $sessionDir = $chunksRoot . DIRECTORY_SEPARATOR . $sessionNames[$sessionRotation];
        @file_put_contents($sessionCursorPath, $sessionNames[$sessionRotation]);
        if (!is_dir($sessionDir)) {
            continue;
        }
        // 只处理 <32位hex> 会话目录, 跳过 .trash/.gc 之类
        if (!preg_match('/\A[a-f0-9]{32}\z/', basename($sessionDir))) {
            continue;
        }

        $sessionLockPath = $sessionDir . DIRECTORY_SEPARATOR . '.lock';
        $sessionLock = @fopen($sessionLockPath, 'c');
        if ($sessionLock === false) {
            continue;
        }
        // 非阻塞抢锁: 抢不到说明有请求正在处理该会话, 本轮整目录跳过(下一小时再来)
        if (!flock($sessionLock, LOCK_EX | LOCK_NB)) {
            fclose($sessionLock);
            continue;
        }

        $claim = readMergeClaim($sessionDir);
        if ($claim !== null && claimAge($sessionDir, $claim) < MERGE_CLAIM_TTL) {
            // 正在合并: 只清中断的 tmp, 绝不碰 .merging/.done
            foreach ((array) glob($sessionDir . DIRECTORY_SEPARATOR . '.*.tmp') as $liveTmpPath) {
                $liveTmpTime = @filemtime($liveTmpPath);
                if ($liveTmpTime !== false && $liveTmpTime < $now - ORPHAN_TTL) {
                    @unlink($liveTmpPath);
                }
            }
            flock($sessionLock, LOCK_UN);
            fclose($sessionLock);
            continue;
        }
        if ($claim !== null) {
            @unlink($sessionDir . DIRECTORY_SEPARATOR . '.merging');   // 过期声明
        }

        // 2. 中断的分片上传临时文件
        foreach ((array) glob($sessionDir . DIRECTORY_SEPARATOR . '.*.tmp') as $orphanTmpPath) {
            $orphanTmpTime = @filemtime($orphanTmpPath);
            if ($orphanTmpTime !== false && $orphanTmpTime < $now - ORPHAN_TTL) {
                @unlink($orphanTmpPath);
            }
        }

        // 3. .done 有效性判定(全程 fail-closed): 只有"标记能解析且成品存在且大小一致"才算有效.
        // 这里刻意不做时间过期: 成品是长期保留的, 标记一旦过期消失, 成品就变成"无引用的孤儿"被删,
        // 等价于"上传的文件 N 天后自动消失". 同理, 标记坏掉或成品暂时不可见时既不删标记也不回收目录 ——
        // "成品不见了"可能是备份还原/共享盘断连这类临时状态, 删掉标记就再也没有恢复的机会
        $doneState = readMergeMarkerState($sessionDir);
        if ($doneState === false) {
            flock($sessionLock, LOCK_UN);
            fclose($sessionLock);
            continue;   // 标记存在但读不出: 引用不明确, 本轮整目录跳过
        }
        $done = $doneState;
        if ($done !== null) {
            $doneFinalPath = $uploadRoot . DIRECTORY_SEPARATOR . $done['fileName'];
            $doneBroken = !is_file($doneFinalPath) || (int) @filesize($doneFinalPath) !== (int) $done['fileSize'];
            if ($doneBroken) {
                // 保守保留标记; 人工确认成品确实已删除后再手工清理 .done 即可恢复回收能力
                flock($sessionLock, LOCK_UN);
                fclose($sessionLock);
                continue;
            }
        }
        if ($done !== null) {
            flock($sessionLock, LOCK_UN);
            fclose($sessionLock);
            continue;   // 标记有效, 会话目录要保留(幂等依赖它)
        }

        // 还有数据(分片/临时文件)或刚创建不久的会话目录, 一律保留
        $hasData = glob($sessionDir . DIRECTORY_SEPARATOR . '*.chunk')
            || glob($sessionDir . DIRECTORY_SEPARATOR . '.*.tmp');
        $sessionTime = @filemtime($sessionDir);
        $idle = $sessionTime !== false && $sessionTime <= $now - IDLE_TTL;
        flock($sessionLock, LOCK_UN);
        fclose($sessionLock);
        if ($hasData || !$idle) {
            continue;
        }

        // 空会话目录回收: 整个目录 rename 进回收站, 再删其中的 .lock.
        // 不能"解锁后 unlink(.lock) 再 rmdir" —— .lock 一旦被删, 同 fileMd5 的新请求会 fopen 到新的 inode,
        // flock 的互斥语义就失效了(本文件其它地方正依赖这一不变式). rename 目录是原子的:
        // Windows 上目录内还有打开的句柄会直接失败(天然安全), POSIX 上旧 inode 仍可用, 但新请求会 mkdir 一个干净目录
        $trashPath = $trashRoot . DIRECTORY_SEPARATOR . basename($sessionDir) . '-' . uniqid('', true);
        if (!@rename($sessionDir, $trashPath)) {
            continue;
        }
        // 窗口内刚有请求往里写了数据 → 原样搬回去, 本轮放弃
        if (glob($trashPath . DIRECTORY_SEPARATOR . '*.chunk') || glob($trashPath . DIRECTORY_SEPARATOR . '.*.tmp')) {
            @rename($trashPath, $sessionDir);
            continue;
        }
        @unlink($trashPath . DIRECTORY_SEPARATOR . '.lock');
        @rmdir($trashPath);
    }
}

/**
 * 生成合并后的最终文件名
 *
 * 由 fileMd5 + 白名单扩展名决定. 注意扩展名确实来自客户端文件名, 所以同一内容换个名字上传会算出不同路径;
 * 幂等因此不依赖"路径相同", 而是依赖 .done 标记: 首次合并后同一 fileMd5 一律复用 .done 记录的路径
 * (见 merge 分支的幂等检查). 白名单外的后缀(php/phtml/cgi 等可执行后缀)统一降级为 bin,
 * 避免上传目录内的文件被当作脚本执行
 */
function sniffMimeType($path) {
    if (!class_exists('finfo')) {
        return '';
    }
    $finfo = @finfo_open(FILEINFO_MIME_TYPE);
    if ($finfo === false) {
        return '';
    }
    $mime = @finfo_file($finfo, $path);
    finfo_close($finfo);
    return is_string($mime) ? strtolower($mime) : '';
}

/**
 * zip 容器是否是 OOXML(docx/xlsx/pptx), 只读中央目录不解压
 *
 * Office 文档本身就是 zip, libmagic 只能识别到 application/zip; 客户端没给出可用后缀时只能靠内部结构区分.
 * 非 OOXML 或无法判定返回空串, 调用方继续按 zip 处理
 */
function sniffOoxmlExt($path) {
    if (!class_exists('ZipArchive')) {
        return '';
    }
    $zip = new ZipArchive();
    if (@$zip->open($path, ZipArchive::CHECKCONS) !== true) {
        return '';
    }
    // 病态 zip(几十万条目)直接放弃, 避免逐个 locateName 扫描把合并请求拖慢
    if ($zip->numFiles > 5000) {
        $zip->close();
        return '';
    }
    $ext = '';
    if ($zip->locateName('[Content_Types].xml') !== false) {
        if ($zip->locateName('word/document.xml') !== false) {
            $ext = 'docx';
        } elseif ($zip->locateName('xl/workbook.xml') !== false) {
            $ext = 'xlsx';
        } elseif ($zip->locateName('ppt/presentation.xml') !== false) {
            $ext = 'pptx';
        }
    }
    $zip->close();
    return $ext;
}

function buildMergedFileName($fileMd5, $originalName, $probePath = null) {
    static $allowedExt = array(
        'mp4', 'mkv', 'mov', 'avi', 'webm', 'flv', 'wmv', 'm4v', 'ts', '3gp',
        'mp3', 'm4a', 'aac', 'wav', 'flac', 'ogg',
        'jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'heic',
        'pdf', 'zip', '7z', 'rar', 'txt', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx',
        'apk', 'bin', 'json', 'xml', 'md', 'log', 'csv', 'tar', 'gz', 'bz2', 'xz'
    );
    // 嗅探结果的反查表: 只映射到白名单内的后缀, 未命中的一律 bin
    static $mimeExtMap = array(
        'video/mp4' => 'mp4',
        'video/x-m4v' => 'm4v',
        'video/x-matroska' => 'mkv',
        'video/quicktime' => 'mov',
        'video/x-msvideo' => 'avi',
        'video/webm' => 'webm',
        'video/ogg' => 'ogg',
        'video/x-flv' => 'flv',
        'video/x-ms-wmv' => 'wmv',
        'video/x-ms-asf' => 'wmv',
        'video/mp2t' => 'ts',
        'video/3gpp' => '3gp',
        'audio/3gpp' => '3gp',
        'audio/mpeg' => 'mp3',
        'audio/mp4' => 'm4a',
        'audio/x-m4a' => 'm4a',
        'audio/aac' => 'aac',
        'audio/x-aac' => 'aac',
        'audio/x-hx-aac-adts' => 'aac',
        'audio/wav' => 'wav',
        'audio/x-wav' => 'wav',
        'audio/flac' => 'flac',
        'audio/x-flac' => 'flac',
        'audio/ogg' => 'ogg',
        'image/jpeg' => 'jpg',
        'image/png' => 'png',
        'image/gif' => 'gif',
        'image/webp' => 'webp',
        'image/bmp' => 'bmp',
        'image/x-ms-bmp' => 'bmp',
        'image/heic' => 'heic',
        'image/heif' => 'heic',
        'application/pdf' => 'pdf',
        'application/zip' => 'zip',
        'application/x-7z-compressed' => '7z',
        'application/x-rar' => 'rar',
        'application/xml' => 'xml',
        'application/json' => 'json',
        'application/vnd.rar' => 'rar',
        'text/plain' => 'txt',
        'application/msword' => 'doc',
        'application/vnd.openxmlformats-officedocument.wordprocessingml.document' => 'docx',
        'application/vnd.ms-excel' => 'xls',
        'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' => 'xlsx',
        'application/vnd.ms-powerpoint' => 'ppt',
        'application/vnd.openxmlformats-officedocument.presentationml.presentation' => 'pptx',
        'application/vnd.android.package-archive' => 'apk'
    );
    $ext = '';
    if (is_string($originalName) && $originalName !== '') {
        // 去掉尾随的点和空格: Windows 下 "报告.docx." / "报告.docx " 很常见,
        // 不清理会让白名单内的后缀失效, 白白退化成嗅探结果
        $extensionBase = rtrim($originalName, ". \t");
        $dot = strrpos($extensionBase, '.');
        if ($dot !== false && $dot < strlen($extensionBase) - 1) {
            $ext = strtolower(substr($extensionBase, $dot + 1));
        }
        // 后缀形状闸门: 含分隔符/超长/非 ASCII 一律视为"没有可信后缀".
        // 调用方已经 basename 过, 这里再挡一层, 避免将来新增调用点漏掉
        if (!preg_match('/\A[a-z0-9]{1,10}\z/', $ext)) {
            $ext = '';
        }
    }
    if (!in_array($ext, $allowedExt, true)) {
        // 用户给的后缀不可信(没有后缀/白名单外): 按文件内容嗅探真实类型.
        // 注意: 白名单内的后缀一律直接采信, 不嗅探 —— Office 文档是 zip 容器, 嗅探会把它误判成 zip
        $ext = '';
        if (is_string($probePath) && $probePath !== '' && is_file($probePath)) {
            $mime = sniffMimeType($probePath);
            if ($mime === '') {
                // 只在完全拿不到类型时记日志: fileinfo 被禁用/magic 库缺失属环境问题, 静默降级无法排查
                error_log('upchunk: finfo sniff failed, ext fallback to bin: ' . $probePath);
            } elseif (isset($mimeExtMap[$mime])) {
                $ext = $mimeExtMap[$mime];
                if ($mime === 'application/zip') {
                    // 无后缀的 docx/xlsx/pptx 同样会被识别成 zip, 再按内部结构区分一次
                    $ooxml = sniffOoxmlExt($probePath);
                    if ($ooxml !== '') {
                        $ext = $ooxml;
                    }
                }
            }
        }
        // 映射结果同样要过白名单: 防止将来维护反查表时混入可执行后缀
        if (!in_array($ext, $allowedExt, true)) {
            $ext = 'bin';
        }
    }
    return $fileMd5 . '.' . $ext;
}
