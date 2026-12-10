# 每天从阿里云 ECS 拉取题库备份到本机 D:\Backups\quiz-aliyun
# 默认以低权只读账号 quizbackup + 严格主机指纹校验（StrictHostKeyChecking=yes）拉取，
# 先下载 .partial 校验非空体积及远端 .sha256 后再原子重命名；图片包只在本地没有同名文件时拉取
# 由 Windows 计划任务 QuizBackupPull 调用
$ErrorActionPreference = 'Stop'
$dest = if ($env:QUIZ_BACKUP_DEST) { $env:QUIZ_BACKUP_DEST } else { 'D:\Backups\quiz-aliyun' }
$log = Join-Path $dest 'pull.log'
$ssh = 'C:\Windows\System32\OpenSSH\ssh.exe'
$scp = 'C:\Windows\System32\OpenSSH\scp.exe'
# 默认使用仅具备 /opt/quiz-backups 只读组权限的低权账号 quizbackup，并开启严格 known_hosts 指纹校验
$hostIp = if ($env:QUIZ_BACKUP_HOST) { $env:QUIZ_BACKUP_HOST } else { '101.37.14.222' }
$sshUser = if ($env:QUIZ_BACKUP_USER) { $env:QUIZ_BACKUP_USER } else { 'quizbackup' }
$strictHostKey = if ($env:QUIZ_BACKUP_STRICT_HOST_KEY) { $env:QUIZ_BACKUP_STRICT_HOST_KEY } else { 'yes' }
$target = "$sshUser@$hostIp"
$key = if ($env:QUIZ_BACKUP_KEY) { $env:QUIZ_BACKUP_KEY } else { Join-Path $env:USERPROFILE '.ssh\aliyun.pem' }
$known = if ($env:QUIZ_BACKUP_KNOWN_HOSTS) { $env:QUIZ_BACKUP_KNOWN_HOSTS } else { Join-Path $env:USERPROFILE '.ssh\known_hosts' }
$sshArgs = @('-i', $key, '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=15',
    '-o', 'ServerAliveInterval=15', '-o', 'ServerAliveCountMax=3',
    '-o', "StrictHostKeyChecking=$strictHostKey", '-o', "UserKnownHostsFile=$known")
# 全库自定义压缩 dump 最小合理阈值（1 MB，实际约 30~50 MB，防止空文件或残损截断包覆盖完好备份）
$minDumpBytes = 1MB

New-Item -ItemType Directory -Force -Path $dest | Out-Null

function Write-Log([string]$message) {
    $now = Get-Date -Format 'yyyy-MM-dd HH:mm:ss'
    "$now $message" | Out-File -Append -Encoding utf8 $log
}

# 计划任务可能在睡眠唤醒后立刻启动，先等网络与 22 端口就绪（最多 10 分钟）
function Wait-RemoteReady {
    $deadline = (Get-Date).AddMinutes(10)
    while ((Get-Date) -lt $deadline) {
        try {
            $probe = Test-NetConnection -ComputerName $hostIp -Port 22 -WarningAction SilentlyContinue
            if ($probe.TcpTestSucceeded) { return }
        } catch { }
        Start-Sleep -Seconds 15
    }
    throw "等待 ${hostIp}:22 超时（10 分钟）"
}

# 统一重试：失败后退避 20/40 秒，共 3 次
function Invoke-Retry([scriptblock]$Action, [string]$Label, [int]$Attempts = 3) {
    for ($i = 1; $i -le $Attempts; $i++) {
        try {
            $result = & $Action
            if ($null -eq $result -or ($result -is [array] -and $result.Count -eq 0) -or
                ($result -is [string] -and $result.Trim() -eq '')) {
                throw "空输出"
            }
            return $result
        } catch {
            if ($i -eq $Attempts) { throw "$Label 失败（第 $i 次）：$($_.Exception.Message)" }
            Start-Sleep -Seconds (20 * $i)
        }
    }
}

try {
    $script:shaState = 'missing'
    Wait-RemoteReady

    # 先取远端最新文件路径并校验文件名格式
    $latestDump = Invoke-Retry {
        $out = & $ssh -n @sshArgs $target "ls -1t /opt/quiz-backups/quiz-*.dump 2>/dev/null | head -1"
        if ($LASTEXITCODE -ne 0) { throw "ssh exit $LASTEXITCODE" }
        ($out | Out-String).Trim()
    } '获取远端 dump 列表'
    if ($latestDump -notmatch '^/opt/quiz-backups/quiz-[0-9A-Za-z_-]+\.dump$') {
        throw "远端 dump 路径格式异常: $latestDump"
    }

    $latestAssets = ''
    try {
        $candidate = (& $ssh -n @sshArgs $target "ls -1t /opt/quiz-backups/assets-*.tar.gz 2>/dev/null | head -1" | Out-String).Trim()
        if ($candidate -match '^/opt/quiz-backups/assets-[0-9A-Za-z_-]+\.tar\.gz$') {
            $latestAssets = $candidate
        }
    } catch {
        $latestAssets = ''
    }

    $dumpName = Split-Path $latestDump -Leaf
    $localDump = Join-Path $dest $dumpName
    $partialDump = "$localDump.partial"
    $localSha = "$localDump.sha256"
    $shaState = 'missing'

    Invoke-Retry {
        if (Test-Path $partialDump) { Remove-Item -Force $partialDump }
        & $scp @sshArgs -q "${target}:$latestDump" $partialDump
        if ($LASTEXITCODE -ne 0) { throw "scp dump exit $LASTEXITCODE" }
        if (-not (Test-Path $partialDump)) { throw "未生成本地临时 dump 文件" }
        $size = (Get-Item $partialDump).Length
        if ($size -lt $minDumpBytes) {
            Remove-Item -Force $partialDump
            throw "dump 文件体积过小（$size bytes），疑似损坏"
        }

        # 探测并拉取远端 .sha256（在远端先判断存在再 cat，避免 PowerShell 5.1 下 scp 2>$null 误抛终止异常）
        $remoteSha = (& $ssh -n @sshArgs $target "if [ -f '${latestDump}.sha256' ]; then cat '${latestDump}.sha256'; fi" | Out-String).Trim()
        if ($LASTEXITCODE -ne 0) { throw "ssh 校验 sha256 退出码异常: $LASTEXITCODE" }
        if ($remoteSha -ne '') {
            $expectedHash = ($remoteSha.Split()[0]).ToLowerInvariant()
            if ($expectedHash -notmatch '^[0-9a-f]{64}$') {
                Remove-Item -Force $partialDump -ErrorAction SilentlyContinue
                throw "远端 sha256 格式异常: $expectedHash"
            }
            $actualHash = (Get-FileHash -Algorithm SHA256 -Path $partialDump).Hash.ToLowerInvariant()
            if ($actualHash -ne $expectedHash) {
                Remove-Item -Force $partialDump -ErrorAction SilentlyContinue
                throw "dump SHA256 校验失败: expected=$expectedHash actual=$actualHash"
            }
            [System.IO.File]::WriteAllText($localSha, "$expectedHash`n", [System.Text.UTF8Encoding]::new($false))
            $script:shaState = 'verified'
        } else {
            $script:shaState = 'missing'
        }

        Move-Item -Force $partialDump $localDump
        "ok"
    } '拉取并校验 dump' | Out-Null
    $shaState = $script:shaState

    # 图片包每周日才生成；本地已有同名文件就跳过，避免每天重复拉 40MB
    # 图片拉取失败不阻断数据库备份，只记录退出码并清理残损临时文件
    $assetCode = 'none'
    $assetAction = 'none'
    if ($latestAssets -ne '') {
        $assetName = Split-Path $latestAssets -Leaf
        $localAsset = Join-Path $dest $assetName
        $partialAsset = "$localAsset.partial"
        if (Test-Path $localAsset) {
            $assetCode = 'skip'
            $assetAction = 'exists'
        } else {
            if (Test-Path $partialAsset) { Remove-Item -Force $partialAsset }
            & $scp @sshArgs -q "${target}:$latestAssets" $partialAsset
            $assetCode = $LASTEXITCODE
            if ($LASTEXITCODE -eq 0 -and (Test-Path $partialAsset) -and (Get-Item $partialAsset).Length -gt 0) {
                Move-Item -Force $partialAsset $localAsset
                $assetAction = 'pulled'
            } else {
                if (Test-Path $partialAsset) { Remove-Item -Force $partialAsset }
                $assetAction = 'failed'
            }
        }
    }

    # 本地保留：数据库及其摘要 30 天，图片包 56 天（仅在本次 dump 校验成功后执行轮转）
    Get-ChildItem $dest -Filter 'quiz-*.dump*' |
        Where-Object { $_.LastWriteTime -lt (Get-Date).AddDays(-30) } |
        Remove-Item -Force
    Get-ChildItem $dest -Filter 'assets-*.tar.gz*' |
        Where-Object { $_.LastWriteTime -lt (Get-Date).AddDays(-56) } |
        Remove-Item -Force

    $dumps = (Get-ChildItem $dest -Filter 'quiz-*.dump' | Measure-Object).Count
    $assets = (Get-ChildItem $dest -Filter 'assets-*.tar.gz' | Measure-Object).Count
    Write-Log "OK dump=$dumpName sha256=$shaState dumps=$dumps assets=$assets asset_action=$assetAction asset_scp_exit=$assetCode"
} catch {
    Write-Log "FAIL: $($_.Exception.Message)"
    exit 1
}
