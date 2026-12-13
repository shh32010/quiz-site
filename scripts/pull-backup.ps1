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
# 目标主机必须通过 QUIZ_BACKUP_HOST 注入，不在仓库中硬编码公网 IP
$hostIp = if ($null -ne $env:QUIZ_BACKUP_HOST) { $env:QUIZ_BACKUP_HOST.Trim() } else { '' }
$sshUser = if ($null -ne $env:QUIZ_BACKUP_USER) { $env:QUIZ_BACKUP_USER.Trim() } else { 'quizbackup' }
$strictHostKey = if ($null -ne $env:QUIZ_BACKUP_STRICT_HOST_KEY) { $env:QUIZ_BACKUP_STRICT_HOST_KEY.Trim() } else { 'yes' }
$key = if ($env:QUIZ_BACKUP_KEY) { $env:QUIZ_BACKUP_KEY } else { Join-Path $env:USERPROFILE '.ssh\id_ed25519_quizbackup' }
$known = if ($env:QUIZ_BACKUP_KNOWN_HOSTS) { $env:QUIZ_BACKUP_KNOWN_HOSTS } else { Join-Path $env:USERPROFILE '.ssh\known_hosts' }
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

# 校验远端 .sha256 并比对本地临时文件哈希；默认缺失摘要即拒绝落盘
function Confirm-RemoteSha256([string]$RemoteFile, [string]$PartialPath, [string]$LocalShaPath) {
    # 在远端先判断存在再 cat，避免 PowerShell 5.1 下 scp 2>$null 误抛终止异常
    $remoteSha = (& $ssh -n @sshArgs '--' $target "if [ -f '${RemoteFile}.sha256' ]; then cat '${RemoteFile}.sha256'; fi" | Out-String).Trim()
    if ($LASTEXITCODE -ne 0) { throw "ssh 校验 sha256 退出码异常: $LASTEXITCODE" }
    if ($remoteSha -ne '') {
        $expectedHash = ($remoteSha.Split()[0]).ToLowerInvariant()
        if ($expectedHash -notmatch '^[0-9a-f]{64}$') {
            Remove-Item -Force $PartialPath -ErrorAction SilentlyContinue
            throw "远端 sha256 格式异常: $expectedHash"
        }
        $actualHash = (Get-FileHash -Algorithm SHA256 -Path $PartialPath).Hash.ToLowerInvariant()
        if ($actualHash -ne $expectedHash) {
            Remove-Item -Force $PartialPath -ErrorAction SilentlyContinue
            throw "SHA256 校验失败 ($RemoteFile): expected=$expectedHash actual=$actualHash"
        }
        [System.IO.File]::WriteAllText($LocalShaPath, "$expectedHash`n", [System.Text.UTF8Encoding]::new($false))
        return 'verified'
    }
    if ($env:QUIZ_BACKUP_ALLOW_MISSING_SHA -eq '1') {
        return 'missing'
    }
    Remove-Item -Force $PartialPath -ErrorAction SilentlyContinue
    throw "远端缺少 ${RemoteFile}.sha256 校验文件，拒绝落盘（如确认旧档无摘要，可显式设置 QUIZ_BACKUP_ALLOW_MISSING_SHA=1）"
}

$mutex = [System.Threading.Mutex]::new($false, 'Local\QuizBackupPullMutex')
$hasMutex = $false

try {
    try {
        $hasMutex = $mutex.WaitOne(0)
    } catch [System.Threading.AbandonedMutexException] {
        $hasMutex = $true
    }
    if (-not $hasMutex) {
        Write-Log 'SKIP: 已有离机备份任务正在运行，本次跳过'
        exit 0
    }

    # 输入参数白名单校验，防止以 '-' 开头或异常主机名引发 OpenSSH 参数注入
    if ([string]::IsNullOrWhiteSpace($hostIp)) {
        throw '请先配置环境变量 QUIZ_BACKUP_HOST（远端备份主机 IP 或域名）'
    }
    if ($hostIp.StartsWith('-') -or $hostIp -notmatch '^([0-9]{1,3}(\.[0-9]{1,3}){3}|[0-9a-fA-F:]+|[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*)$') {
        throw "QUIZ_BACKUP_HOST 格式非法: $hostIp"
    }
    if ($sshUser -notmatch '^[a-z_][a-z0-9_-]{0,31}$') {
        throw "QUIZ_BACKUP_USER 格式非法: $sshUser"
    }
    if ($strictHostKey -ne 'yes') {
        throw "StrictHostKeyChecking 必须固定为 yes，当前值非法: $strictHostKey"
    }
    $target = "$sshUser@$hostIp"
    $sshArgs = @('-i', $key, '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=15',
        '-o', 'ServerAliveInterval=15', '-o', 'ServerAliveCountMax=3',
        '-o', "StrictHostKeyChecking=$strictHostKey", '-o', "UserKnownHostsFile=$known")

    $script:shaState = 'missing'
    Wait-RemoteReady

    # 先取远端最新文件路径并校验文件名格式
    $latestDump = Invoke-Retry {
        $out = & $ssh -n @sshArgs '--' $target "ls -1t /opt/quiz-backups/quiz-*.dump 2>/dev/null | head -1"
        if ($LASTEXITCODE -ne 0) { throw "ssh exit $LASTEXITCODE" }
        ($out | Out-String).Trim()
    } '获取远端 dump 列表'
    if ($latestDump -notmatch '^/opt/quiz-backups/quiz-[0-9A-Za-z_-]+\.dump$') {
        throw "远端 dump 路径格式异常: $latestDump"
    }

    $latestAssets = ''
    try {
        $candidate = (& $ssh -n @sshArgs '--' $target "ls -1t /opt/quiz-backups/assets-*.tar.gz 2>/dev/null | head -1" | Out-String).Trim()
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
        & $scp @sshArgs -q '--' "${target}:$latestDump" $partialDump
        if ($LASTEXITCODE -ne 0) { throw "scp dump exit $LASTEXITCODE" }
        if (-not (Test-Path $partialDump)) { throw "未生成本地临时 dump 文件" }
        $size = (Get-Item $partialDump).Length
        if ($size -lt $minDumpBytes) {
            Remove-Item -Force $partialDump
            throw "dump 文件体积过小（$size bytes），疑似损坏"
        }

        $script:shaState = Confirm-RemoteSha256 -RemoteFile $latestDump -PartialPath $partialDump -LocalShaPath $localSha

        Move-Item -Force $partialDump $localDump
        "ok"
    } '拉取并校验 dump' | Out-Null
    $shaState = $script:shaState

    # 图片包每周日才生成；本地已有同名文件就跳过，避免每天重复拉 40MB
    # 图片拉取失败不阻断数据库备份，使用退避重试并校验远端 .sha256 后再原子落盘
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
            $script:lastAssetExit = $null
            try {
                Invoke-Retry {
                    if (Test-Path $partialAsset) { Remove-Item -Force $partialAsset }
                    & $scp @sshArgs -q '--' "${target}:$latestAssets" $partialAsset
                    $script:lastAssetExit = $LASTEXITCODE
                    if ($LASTEXITCODE -ne 0) { throw "scp assets exit $LASTEXITCODE" }
                    if (-not (Test-Path $partialAsset) -or (Get-Item $partialAsset).Length -le 0) {
                        Remove-Item -Force $partialAsset -ErrorAction SilentlyContinue
                        throw "未生成有效临时图片包文件"
                    }
                    Confirm-RemoteSha256 -RemoteFile $latestAssets -PartialPath $partialAsset -LocalShaPath "$localAsset.sha256" | Out-Null
                    Move-Item -Force $partialAsset $localAsset
                    "ok"
                } '拉取并校验图片包' | Out-Null
                $assetCode = 0
                $assetAction = 'pulled'
            } catch {
                if (Test-Path $partialAsset) { Remove-Item -Force $partialAsset -ErrorAction SilentlyContinue }
                $assetCode = if ($null -ne $script:lastAssetExit) { $script:lastAssetExit } else { 1 }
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
    $staleWarning = 'false'
    if ($dumpName -match '^quiz-(\d{8}-\d{4})\.dump$') {
        try {
            $dumpTime = [datetime]::ParseExact($matches[1], 'yyyyMMdd-HHmm', [System.Globalization.CultureInfo]::InvariantCulture)
            if (((Get-Date) - $dumpTime).TotalHours -gt 36) {
                $staleWarning = 'true'
            }
        } catch { }
    }
    if ($assetAction -eq 'failed') {
        Write-Log "PARTIAL dump=$dumpName sha256=$shaState stale_warning=$staleWarning dumps=$dumps assets=$assets asset_action=$assetAction asset_scp_exit=$assetCode"
        exit 1
    }
    Write-Log "OK dump=$dumpName sha256=$shaState stale_warning=$staleWarning dumps=$dumps assets=$assets asset_action=$assetAction asset_scp_exit=$assetCode"
} catch {
    Write-Log "FAIL: $($_.Exception.Message)"
    exit 1
} finally {
    if ($hasMutex) {
        try { $mutex.ReleaseMutex() } catch { }
    }
    $mutex.Dispose()
}
