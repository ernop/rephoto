# What the RephotoLocal task runs (install-task.ps1): server.py, hidden, until it exits; its output in data\.
$ErrorActionPreference = 'Stop'
$dataDir = Join-Path $PSScriptRoot 'data'
New-Item -ItemType Directory -Force -Path $dataDir | Out-Null
# Straight to files: PowerShell's pipeline would hold back the server's stderr.
$process = Start-Process -FilePath 'C:\Windows\py.exe' -ArgumentList @('-3', '-X', 'utf8', '-u', 'server.py') -WorkingDirectory $PSScriptRoot -WindowStyle Hidden -RedirectStandardError (Join-Path $dataDir 'server.log') -RedirectStandardOutput (Join-Path $dataDir 'server.stdout.log') -PassThru
$process.WaitForExit()
exit $process.ExitCode
