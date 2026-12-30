<#
 Builds dist\installer\PersonalServer-Setup.exe from dist\PersonalServer with Inno Setup 6.
 Optional: put the WinFsp installer you downloaded from https://winfsp.dev/rel/ at installer\redist\winfsp.msi to bundle it
 (WinFsp is free software; check its licence before redistributing it).
#>
param([string] $Version = '1.3.0')
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $root 'dist\PersonalServer\PersonalServer.exe'))) { & "$PSScriptRoot\publish.ps1" }
$candidates = @("${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe", "$env:ProgramFiles\Inno Setup 6\ISCC.exe", "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe")
$iscc = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $iscc) { $c = Get-Command ISCC.exe -ErrorAction SilentlyContinue; if ($c) { $iscc = $c.Source } }
if (-not $iscc) { throw 'Inno Setup 6 was not found. Install it from https://jrsoftware.org/isinfo.php and run this again.' }
& $iscc "/DAppVersion=$Version" (Join-Path $root 'installer\PersonalServer.iss')
if ($LASTEXITCODE -ne 0) { throw 'Inno Setup reported an error.' }
