#requires -Version 5.1
<#
TakeOne local dev stack: one PowerShell process supervises the Java backend (:3000)
and the Vite web app (:5173). Agent usage: run `bun run dev:stack` in a managed
background job and wait for `[dev] stack ready ...`. Use `bun run dev:status` to
probe readiness without starting anything.
#>
[CmdletBinding()]
param(
    [switch]$Check,
    [switch]$Help
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$RootDir = Split-Path -Parent $PSScriptRoot
$BackendPort = 3000
$WebPort = 5173
$BackendUrl = "http://127.0.0.1:$BackendPort"
$WebUrl = "http://127.0.0.1:$WebPort"
$ReadyTimeoutSeconds = 180
$ProbeTimeoutSeconds = 3
$LogDir = Join-Path $RootDir '.tmp/dev-stack'
$Logs = @{
    backend    = Join-Path $LogDir 'backend.log'
    backendErr = Join-Path $LogDir 'backend.err.log'
    web        = Join-Path $LogDir 'web.log'
    webErr     = Join-Path $LogDir 'web.err.log'
}

function Show-Help {
    Write-Host @"
TakeOne local dev stack

  bun run dev:stack    start/reuse Java backend (:3000) + Vite web (:5173); run in a background job
  bun run dev:status   readiness probe only (exit 0 means everything is ready)
  -Help                show this help

Ready line: [dev] stack ready backend=http://127.0.0.1:3000 web=http://127.0.0.1:5173
Logs: .tmp/dev-stack/
"@
}

function Read-EnvFile {
    param([Parameter(Mandatory)][string]$Path)
    $map = @{}
    foreach ($rawLine in [System.IO.File]::ReadAllLines($Path)) {
        $line = $rawLine.Trim()
        if (-not $line -or $line.StartsWith('#')) { continue }
        $eq = $line.IndexOf('=')
        if ($eq -le 0) { continue }
        $key = $line.Substring(0, $eq).Trim()
        $value = $line.Substring($eq + 1).Trim()
        $map[$key] = $value
    }
    return $map
}

function Test-IsAbsolutePath {
    param([string]$Value)
    return ($Value -match '^[A-Za-z]:[\\/]') -or $Value.StartsWith('\\')
}

function Test-TcpConnect {
    param(
        [Parameter(Mandatory)][string]$TargetHost,
        [Parameter(Mandatory)][int]$Port,
        [int]$TimeoutMs = 1000
    )
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        $task = $client.ConnectAsync($TargetHost, $Port)
        if ($task.Wait($TimeoutMs)) {
            return $client.Connected
        }
        return $false
    }
    catch {
        return $false
    }
    finally {
        $client.Dispose()
    }
}

function Invoke-Probe {
    param([Parameter(Mandatory)][string]$Url)
    $response = $null
    try {
        $request = [System.Net.HttpWebRequest]::Create($Url)
        $request.Method = 'GET'
        $request.Timeout = $ProbeTimeoutSeconds * 1000
        $request.ReadWriteTimeout = $ProbeTimeoutSeconds * 1000
        $request.Proxy = $null
        $request.AllowAutoRedirect = $true
        $request.KeepAlive = $false
        try {
            $response = $request.GetResponse()
        }
        catch [System.Net.WebException] {
            if ($null -eq $_.Exception.Response) {
                return [pscustomobject]@{ Status = 0; Body = '' }
            }
            $response = $_.Exception.Response
        }
        $status = [int]$response.StatusCode
        $stream = $response.GetResponseStream()
        $body = ''
        if ($null -ne $stream) {
            $reader = New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)
            try {
                $body = $reader.ReadToEnd()
            }
            finally {
                $reader.Dispose()
                $stream.Dispose()
            }
        }
        return [pscustomobject]@{
            Status = $status
            Body   = $body
        }
    }
    catch {
        return [pscustomobject]@{ Status = 0; Body = '' }
    }
    finally {
        if ($null -ne $response) {
            $response.Close()
        }
    }
}

function Get-StackStatus {
    $backendBoot = Invoke-Probe "$BackendUrl/api/auth/bootstrap"
    $webHome = Invoke-Probe "$WebUrl/"
    $proxyBoot = Invoke-Probe "$WebUrl/api/auth/bootstrap"
    $guarded = Invoke-Probe "$WebUrl/api/settings/get"

    $result = [pscustomobject]@{
        BackendOk   = ($backendBoot.Status -eq 200)
        WebOk       = ($webHome.Status -eq 200 -and $webHome.Body.Contains('TakeOne'))
        ProxyOk     = ($proxyBoot.Status -eq 200)
        AuthBoundary = ($guarded.Status -eq 401)
    }
    $result | Add-Member -NotePropertyName Healthy -NotePropertyValue ($result.BackendOk -and $result.WebOk -and $result.ProxyOk -and $result.AuthBoundary)
    $summaryParts = @(
        ("backend={0}" -f $(if ($result.BackendOk) { 'ok' } else { 'down' })),
        ("web={0}" -f $(if ($result.WebOk) { 'ok' } else { 'down' })),
        ("proxy={0}" -f $(if ($result.ProxyOk) { 'ok' } else { 'down' })),
        ("authBoundary={0}" -f $(if ($result.AuthBoundary) { '401' } else { 'down' }))
    )
    $result | Add-Member -NotePropertyName Summary -NotePropertyValue ($summaryParts -join ' ')
    return $result
}

function Get-DbTarget {
    param([string]$JdbcUrl)
    if ($JdbcUrl -match '^jdbc:postgresql://(\[[^\]]+\]|[^/:?]+)(?::(\d+))?/') {
        $dbHost = $Matches[1].Trim('[', ']')
        $dbPort = if ($Matches.Count -ge 3 -and $Matches[2]) { [int]$Matches[2] } else { 5432 }
        return @{ Host = $dbHost; Port = $dbPort }
    }
    return $null
}

function Show-LogTail {
    param(
        [Parameter(Mandatory)][string]$Label,
        [Parameter(Mandatory)][string]$Path,
        [int]$LineCount = 25
    )
    if (-not (Test-Path -LiteralPath $Path)) { return }
    try {
        $lines = @(Get-Content -LiteralPath $Path -Tail $LineCount -ErrorAction Stop | Where-Object { $_.Trim() })
    }
    catch {
        return
    }
    if ($lines.Count -eq 0) { return }
    [Console]::Error.WriteLine("[dev] --- last $($lines.Count) lines: $Label ---")
    foreach ($line in $lines) {
        [Console]::Error.WriteLine("  | $line")
    }
}

function Show-Logs {
    foreach ($name in @('backend', 'backendErr', 'web', 'webErr')) {
        Show-LogTail -Label ((Join-Path '.tmp/dev-stack' (Split-Path -Leaf $Logs[$name])) -replace '\\', '/') -Path $Logs[$name]
    }
}

function Set-ChildEnvironment {
    param([Parameter(Mandatory)][hashtable]$EnvMap)

    foreach ($key in @('HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'http_proxy', 'https_proxy', 'all_proxy', 'SERVER__PORT', 'SERVER__HOST', 'NODE_OPTIONS', 'ELECTRON_RUN_AS_NODE')) {
        Remove-Item -Path "Env:$key" -ErrorAction SilentlyContinue
    }

    foreach ($key in $EnvMap.Keys) {
        Set-Item -Path "Env:$key" -Value ([string]$EnvMap[$key])
    }

    $dataDir = [string]$EnvMap['TOONFLOW_DATA_DIR']
    if (-not $dataDir -or -not (Test-IsAbsolutePath $dataDir)) {
        $dataDir = Join-Path $RootDir 'data'
    }
    $env:TOONFLOW_DATA_DIR = $dataDir
    $env:NO_PROXY = 'localhost,127.0.0.1,::1,192.168.1.102'
    $env:no_proxy = $env:NO_PROXY
    $env:SERVER_ADDRESS = '127.0.0.1'
}

function Start-Backend {
    $serverDir = Join-Path $RootDir 'apps/server'
    $cmd = if ($env:ComSpec) { $env:ComSpec } else { 'cmd.exe' }
    $params = @{
        FilePath               = $cmd
        ArgumentList           = @('/d', '/s', '/c', 'mvn -B -ntp spring-boot:run')
        WorkingDirectory       = $serverDir
        WindowStyle            = 'Hidden'
        PassThru               = $true
        RedirectStandardOutput = $Logs.backend
        RedirectStandardError  = $Logs.backendErr
    }
    return Start-Process @params
}

function Start-Web {
    $webDir = Join-Path $RootDir 'apps/web'
    $nodeExe = (Get-Command node.exe -ErrorAction Stop).Source
    $viteBin = Join-Path $webDir 'node_modules/vite/bin/vite.js'
    $preload = Join-Path $RootDir 'scripts/devVitePreload.cjs'
    if (-not (Test-Path -LiteralPath $viteBin)) {
        throw "Vite CLI not found at apps/web/node_modules/vite/bin/vite.js; run bun install first"
    }
    $params = @{
        FilePath               = $nodeExe
        ArgumentList           = @('--require', $preload, $viteBin, '--host', '127.0.0.1', '--strictPort')
        WorkingDirectory       = $webDir
        WindowStyle            = 'Hidden'
        PassThru               = $true
        RedirectStandardOutput = $Logs.web
        RedirectStandardError  = $Logs.webErr
    }
    return Start-Process @params
}

function Stop-ProcessTree {
    param($Process)
    if ($null -eq $Process) { return }
    try {
        $Process.Refresh()
        if (-not $Process.HasExited) {
            & taskkill.exe /PID $Process.Id /T /F 2>$null | Out-Null
        }
    }
    catch {
        # process already exited
    }
}

if ($Help) {
    Show-Help
    exit 0
}

if ($Check) {
    $status = Get-StackStatus
    Write-Host "[dev] status $($status.Summary)"
    if ($status.Healthy) { exit 0 } else { exit 1 }
}

$initial = Get-StackStatus
if ($initial.Healthy) {
    Write-Host "[dev] already running backend=$BackendUrl web=$WebUrl"
    exit 0
}

$backendBusy = Test-TcpConnect -TargetHost '127.0.0.1' -Port $BackendPort -TimeoutMs 700
$webBusy = Test-TcpConnect -TargetHost '127.0.0.1' -Port $WebPort -TimeoutMs 700
if ($backendBusy -or $webBusy) {
    $busyText = @()
    if ($backendBusy) { $busyText += ":$BackendPort busy" }
    if ($webBusy) { $busyText += ":$WebPort busy" }
    [Console]::Error.WriteLine("[dev] port conflict ($($busyText -join ', ')); $($initial.Summary). Stop the existing dev job first; this script never kills unknown processes.")
    exit 1
}

$envFile = Join-Path $RootDir '.env.local'
if (-not (Test-Path -LiteralPath $envFile)) {
    [Console]::Error.WriteLine('[dev] missing .env.local; copy .env.example and fill local values first')
    exit 1
}
$envMap = Read-EnvFile -Path $envFile
$missingKeys = @()
foreach ($key in @('TOONFLOW_INTERNAL_TOKEN', 'TOONFLOW_DB_PASSWORD')) {
    if (-not $envMap.ContainsKey($key) -or -not $envMap[$key]) { $missingKeys += $key }
}
if ($missingKeys.Count -gt 0) {
    [Console]::Error.WriteLine("[dev] .env.local missing required keys: $($missingKeys -join ', ')")
    exit 1
}

$dbUrl = if ($envMap.ContainsKey('TOONFLOW_DB_URL')) { [string]$envMap['TOONFLOW_DB_URL'] } else { 'jdbc:postgresql://192.168.1.102:5432/toonflow' }
$dbTarget = Get-DbTarget -JdbcUrl $dbUrl
if ($null -eq $dbTarget) {
    [Console]::Error.WriteLine('[dev] TOONFLOW_DB_URL is not a valid remote PostgreSQL JDBC URL')
    exit 1
}
if (-not (Test-TcpConnect -TargetHost $dbTarget.Host -Port $dbTarget.Port -TimeoutMs 3000)) {
    [Console]::Error.WriteLine("[dev] remote PostgreSQL unreachable at $($dbTarget.Host):$($dbTarget.Port)")
    exit 1
}

New-Item -ItemType Directory -Force -Path $LogDir | Out-Null
Set-ChildEnvironment -EnvMap $envMap

$backendProcess = $null
$webProcess = $null
$failed = $false
$errorMessage = ''

try {
    $backendProcess = Start-Backend
    $webProcess = Start-Web

    $deadline = [DateTime]::UtcNow.AddSeconds($ReadyTimeoutSeconds)
    $last = $null
    $ready = $false
    while ([DateTime]::UtcNow -lt $deadline) {
        if ($backendProcess.HasExited) { throw "backend exited code=$($backendProcess.ExitCode)" }
        if ($webProcess.HasExited) { throw "web exited code=$($webProcess.ExitCode)" }
        $last = Get-StackStatus
        if ($last.Healthy) {
            Start-Sleep -Milliseconds 300
            $backendProcess.Refresh()
            $webProcess.Refresh()
            if (-not $backendProcess.HasExited -and -not $webProcess.HasExited) {
                $ready = $true
                break
            }
        }
        Start-Sleep -Milliseconds 800
    }

    if (-not $ready) {
        $summary = if ($last) { $last.Summary } else { 'no response' }
        throw "timeout after ${ReadyTimeoutSeconds}s ($summary)"
    }

    Write-Host "[dev] stack ready backend=$BackendUrl web=$WebUrl logs=.tmp/dev-stack"

    while ($true) {
        Start-Sleep -Milliseconds 1000
        $backendProcess.Refresh()
        $webProcess.Refresh()
        if ($backendProcess.HasExited) { throw "backend exited unexpectedly code=$($backendProcess.ExitCode)" }
        if ($webProcess.HasExited) { throw "web exited unexpectedly code=$($webProcess.ExitCode)" }
    }
}
catch {
    $failed = $true
    $errorMessage = $_.Exception.Message
}
finally {
    Stop-ProcessTree -Process $backendProcess
    Stop-ProcessTree -Process $webProcess
}

if ($failed) {
    [Console]::Error.WriteLine("[dev] startup failed: $errorMessage")
    Show-Logs
    exit 1
}
