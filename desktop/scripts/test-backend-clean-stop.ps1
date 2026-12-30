# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# The installed app must close its database on Windows sign-out and when setup runs over it (dev-board#3130).
# Runs the real installer and the real app in a disposable Windows Actions runner, never a user profile.
param([Parameter(Mandatory = $true)][string]$InstallerPath)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
if (-not $IsWindows -or $env:GITHUB_ACTIONS -ne 'true' -or -not $env:RUNNER_TEMP) {
    throw 'This test requires a disposable Windows GitHub Actions runner.'
}

$installer = (Resolve-Path -LiteralPath $InstallerPath).Path
$id = [guid]::NewGuid().ToString('N')
$installDir = Join-Path $env:RUNNER_TEMP "clean stop $id"
$exe = Join-Path $installDir 'AI WorkDeck.exe'
$testHome = Join-Path $env:RUNNER_TEMP "clean-stop-home-$id"
$logs = Join-Path $testHome '.aiworkdeck\logs'
$env:AWD_HOME = $testHome
New-Item -ItemType Directory -Force $testHome | Out-Null

Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
public static class SessionEnd {
    delegate bool EnumProc(IntPtr window, IntPtr data);
    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc callback, IntPtr data);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint pid);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll", SetLastError = true)]
    static extern IntPtr SendMessageTimeout(IntPtr window, uint message, UIntPtr w, IntPtr l, uint flags, uint ms, out UIntPtr result);
    public static List<IntPtr> VisibleWindows(int pid) {
        var found = new List<IntPtr>();
        EnumWindows((window, data) => {
            uint owner; GetWindowThreadProcessId(window, out owner);
            if (owner == pid && IsWindowVisible(window)) found.Add(window);
            return true;
        }, IntPtr.Zero);
        return found;
    }
    // What Windows sends on sign-out: WM_QUERYENDSESSION, then WM_ENDSESSION, both with ENDSESSION_LOGOFF.
    public static void Send(IntPtr window) {
        var logoff = new IntPtr(unchecked((int)0x80000000)); UIntPtr result;
        SendMessageTimeout(window, 0x0011, UIntPtr.Zero, logoff, 0, 5000, out result);
        SendMessageTimeout(window, 0x0016, new UIntPtr(1), logoff, 0, 10000, out result);
    }
}
'@

function Read-Log([string]$Name) {
    $path = Join-Path $logs $Name
    if (Test-Path -LiteralPath $path) { return @(Get-Content -LiteralPath $path -Encoding utf8) }
    return @()
}
function Count-Log([string]$Name, [string]$Text) {
    return @(Read-Log $Name | Where-Object { $_.Contains($Text) }).Count
}
function Installed-Processes {
    return @(Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and $_.ExecutablePath.StartsWith($installDir, 'OrdinalIgnoreCase') })
}
function Wait-For([string]$What, [int]$Seconds, [scriptblock]$Check) {
    for ($i = 0; $i -lt $Seconds; $i++) {
        if (& $Check) { return }
        Start-Sleep 1
    }
    Write-Host "Timed out: $What"
    Installed-Processes | Select-Object ProcessId, ParentProcessId, Name | Format-Table | Out-String | Write-Host
    Write-Host '--- desktop.log'; Read-Log 'desktop.log' | Select-Object -Last 40 | Write-Host
    Write-Host '--- backend.log'; Read-Log 'backend.log' | Select-Object -Last 60 | Write-Host
    throw "Timed out after $Seconds s: $What"
}
function Run-Installer([string]$Arguments, [int]$Minutes) {
    $process = Start-Process -FilePath $installer -ArgumentList $Arguments -PassThru
    if (-not $process.WaitForExit($Minutes * 60000)) { throw "Installer exceeded $Minutes minutes" }
    $process.Refresh()
    if ($process.ExitCode -ne 0) { throw "Installer exit code $($process.ExitCode)" }
}
function Start-App([int]$Launch) {
    $process = Start-Process -FilePath $exe -PassThru
    Wait-For "backend start $Launch" 240 { (Count-Log 'backend.log' 'Started CheckbaApplication') -ge $Launch }
    Wait-For 'a visible main window' 120 { [SessionEnd]::VisibleWindows($process.Id).Count -gt 0 }
    Start-Sleep 20
    if ($process.HasExited) { throw 'The app exited by itself' }
    return $process
}
function Assert-ClosedDatabase([int]$Times, [string]$When) {
    # The connection pool is closed by the ordinary Spring shutdown, right before the database; a kill never writes this.
    $closed = Count-Log 'backend.log' 'HikariPool-1 - Shutdown completed'
    if ($closed -ne $Times) {
        Read-Log 'desktop.log' | Select-Object -Last 40 | Write-Host
        Read-Log 'backend.log' | Select-Object -Last 40 | Write-Host
        throw "${When}: expected $Times orderly backend stops, found $closed"
    }
}

try {
    Run-Installer "/S /D=$installDir" 8
    # Nothing from this run may reach a real server.
    foreach ($program in @($exe) + @(Get-ChildItem -LiteralPath $installDir -Recurse -Filter 'java*.exe' | ForEach-Object FullName)) {
        New-NetFirewallRule -DisplayName "clean-stop $id" -Direction Outbound -Program $program -Action Block | Out-Null
    }

    $app = Start-App 1
    $startedAt = Get-Date
    foreach ($window in [SessionEnd]::VisibleWindows($app.Id)) { [SessionEnd]::Send($window) }
    Wait-For 'the app is gone after the sign-out messages' 15 { @(Installed-Processes).Count -eq 0 }
    Write-Host ('sign-out: everything gone after {0:n1} s' -f ((Get-Date) - $startedAt).TotalSeconds)
    $sessionEnd = @(Read-Log 'desktop.log' | Where-Object { $_.Contains('"type":"session-end"') })
    $sessionEnd | Write-Host
    if ($sessionEnd.Count -ne 1 -or -not $sessionEnd[0].Contains('"stopped":true')) { throw 'The shell did not see the backend stop' }
    Assert-ClosedDatabase 1 'Sign-out'
    Write-Host 'PASS: on sign-out the backend closes its database before the app goes.'

    $app = Start-App 2
    $quits = Count-Log 'desktop.log' '"type":"quit-end"'
    $startedAt = Get-Date
    Run-Installer "/S /D=$installDir" 10
    Write-Host ('setup over the running app: finished after {0:n1} s' -f ((Get-Date) - $startedAt).TotalSeconds)
    Read-Log 'desktop.log' | Where-Object { $_.Contains('"type":"quit-') } | Write-Host
    if (-not $app.HasExited) { throw 'The old app is still running' }
    if ((Count-Log 'desktop.log' '"type":"quit-end"') -ne $quits + 1) { throw 'The app did not finish its ordinary quit' }
    Assert-ClosedDatabase 2 'Setup over the running app'
    Write-Host 'PASS: setup lets the running app close its database before replacing the files.'
} finally {
    # Only processes started from this run's own folder.
    foreach ($process in Installed-Processes) { Stop-Process -Id $process.ProcessId -Force -ErrorAction SilentlyContinue }
    Get-NetFirewallRule -DisplayName "clean-stop $id" -ErrorAction SilentlyContinue | Remove-NetFirewallRule
}
