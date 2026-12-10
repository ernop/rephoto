# The RephotoLocal task: run-local.ps1 at this user's sign-in, hidden, on battery too, for as long as it runs; one at a
# time. Run again to replace it and restart server.py with the code as it is now.
$ErrorActionPreference = 'Stop'
$taskName = 'RephotoLocal'
$port = 8793  # server.py's PORT
$runner = Join-Path $PSScriptRoot 'run-local.ps1'

function Test-Port {
    $client = [Net.Sockets.TcpClient]::new()
    try {
        $client.Connect('127.0.0.1', $port)
        return $true
    } catch [Net.Sockets.SocketException] {
        return $false
    } finally {
        $client.Dispose()
    }
}

$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\conhost.exe" -WorkingDirectory $PSScriptRoot -Argument "--headless powershell.exe -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$runner`""
$trigger = New-ScheduledTaskTrigger -AtLogOn -User "$env:USERDOMAIN\$env:USERNAME"
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
$principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -LogonType Interactive -RunLevel Limited
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $trigger -Settings $settings -Principal $principal -Description "Rephoto local phone-pairs viewer, http://rephoto.localhost" -Force | Out-Null

# Stopping the task ends only its conhost.exe; the PowerShell, py.exe and server.py under it keep running, so the
# server is stopped by its port. Get-NetTCPConnection's State can misread listeners on Windows; a listener is the
# socket on the port whose remote port is 0.
Stop-ScheduledTask -TaskName $taskName
$owners = @(Get-NetTCPConnection -LocalPort $port -ErrorAction SilentlyContinue |
    Where-Object { $_.RemotePort -eq 0 -and $_.OwningProcess -gt 0 } | ForEach-Object OwningProcess | Sort-Object -Unique)
foreach ($id in $owners) {
    $commandLine = (Get-CimInstance Win32_Process -Filter "ProcessId = $id").CommandLine
    if ($commandLine -notmatch 'server\.py') { throw "Port $port is held by process $id, which is not server.py: $commandLine" }
    $process = Get-Process -Id $id
    $process.Kill()
    if (-not $process.WaitForExit(10000)) { throw "server.py (process $id) has not exited 10 s after being killed." }
}
if (Test-Port) { throw "Something still answers on port $port after stopping process(es) [$($owners -join ', ')]; find it before starting another server.py." }

Start-ScheduledTask -TaskName $taskName
# server.py answers within about 2 s of starting; no answer in 15 s means it failed to start.
$deadline = (Get-Date).AddSeconds(15)
while (-not (Test-Port)) {
    if ((Get-Date) -gt $deadline) { throw "server.py did not answer on port $port within 15 s: see $(Join-Path $PSScriptRoot 'data\server.log')" }
    Start-Sleep -Milliseconds 300
}
Write-Host "Registered and started ${taskName}: http://rephoto.localhost (http://127.0.0.1:$port/)"
