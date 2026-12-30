<#
 Publishes the app as a self-contained Windows x64 program into dist\PersonalServer (no .NET install needed on the target PC).
 The program's own code is precompiled (ReadyToRun), so it starts faster: Windows doesn't have to compile it again every time the app is opened.
#>
param([ValidateSet('Debug', 'Release')] [string] $Configuration = 'Release')
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root 'dist\PersonalServer'
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
dotnet publish (Join-Path $root 'src\PersonalServer.App\PersonalServer.App.csproj') -c $Configuration -r win-x64 --self-contained true `
    -p:PublishReadyToRun=true -p:DebugType=none -p:DebugSymbols=false -o $out --nologo
if ($LASTEXITCODE -ne 0) { throw 'Publishing failed.' }
Write-Host "Published to $out"
