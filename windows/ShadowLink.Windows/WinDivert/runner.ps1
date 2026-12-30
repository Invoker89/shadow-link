param(
    [Parameter(Mandatory = $true)][string]$ConfigPath
)
$ErrorActionPreference = 'Stop'

function Write-Status([string]$state, [int]$childPid, [int]$exitCode, [string]$message, [string]$statusFile) {
    try {
        $obj = [ordered]@{
            state = $state
            pid = $childPid
            exit_code = $exitCode
            message = $message
            time = (Get-Date).ToString('o')
        }
        $json = $obj | ConvertTo-Json -Compress
        [IO.File]::WriteAllText($statusFile, $json, [Text.UTF8Encoding]::new($false))
    } catch { }
}

function Quote-Arg([string]$a) {
    if ($null -eq $a -or $a.Length -eq 0) { return '""' }
    if ($a -notmatch '[\s"]') { return $a }
    $s = $a -replace '(\\*)"', '$1$1\"'
    $s = $s -replace '(\\+)$', '$1$1'
    return '"' + $s + '"'
}

$cfg = $null
$statusFile = ''
try {
    $cfg = Get-Content -LiteralPath $ConfigPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $exe = [string]$cfg.exe
    $cwd = [string]$cfg.cwd
    $stopFile = [string]$cfg.stopFile
    $statusFile = [string]$cfg.statusFile
    $logFile = [string]$cfg.logFile
    $errFile = [string]$cfg.errFile
    $argList = @($cfg.args | ForEach-Object { [string]$_ })
    $parentPid = 0
    if ($cfg.PSObject.Properties.Name -contains 'parentPid') { $parentPid = [int]$cfg.parentPid }

    Remove-Item -LiteralPath $stopFile -Force -ErrorAction SilentlyContinue
    $logDir = Split-Path -Parent $logFile
    if ($logDir) { New-Item -ItemType Directory -Force -Path $logDir | Out-Null }
    $statusDir = Split-Path -Parent $statusFile
    if ($statusDir) { New-Item -ItemType Directory -Force -Path $statusDir | Out-Null }
    Write-Status 'starting' 0 0 '' $statusFile

    $argLine = ($argList | ForEach-Object { Quote-Arg $_ }) -join ' '
    $p = Start-Process -FilePath $exe -ArgumentList $argLine -WorkingDirectory $cwd -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput $logFile -RedirectStandardError $errFile
    Start-Sleep -Milliseconds 900
    if ($p.HasExited) {
        Write-Status 'exited' $p.Id $p.ExitCode 'winws2 завершился при запуске' $statusFile
        exit 1
    }
    Write-Status 'running' $p.Id 0 '' $statusFile

    while (-not $p.HasExited) {
        if (Test-Path -LiteralPath $stopFile) { break }
        if ($parentPid -gt 0) {
            $parent = Get-Process -Id $parentPid -ErrorAction SilentlyContinue
            if ($null -eq $parent) { break }
        }
        Start-Sleep -Milliseconds 250
    }
    if (-not $p.HasExited) {
        try { & taskkill.exe /PID $p.Id /T /F *> $null } catch { }
        try { if (-not $p.HasExited) { $p.Kill() } } catch { }
        try { [void]$p.WaitForExit(2000) } catch { }
        Write-Status 'stopped' $p.Id 0 '' $statusFile
    } else {
        Write-Status 'exited' $p.Id $p.ExitCode '' $statusFile
    }
    Remove-Item -LiteralPath $stopFile -Force -ErrorAction SilentlyContinue
    exit 0
} catch {
    if ($statusFile) { Write-Status 'error' 0 1 ($_.Exception.Message) $statusFile }
    exit 1
}
