<#
 Builds everything and runs the tests that need no phone.
   .\scripts\build.ps1                 build (Release) and test
   .\scripts\build.ps1 -SkipTests      build only
   .\scripts\build.ps1 -Publish        also publish the app into dist\PersonalServer (self-contained, win-x64)
 Needs the .NET 10 SDK (https://dot.net).
#>
param(
    [ValidateSet('Debug', 'Release')] [string] $Configuration = 'Release',
    [switch] $SkipTests,
    [switch] $Publish
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    Write-Host "dotnet $(dotnet --version)"
    dotnet build PersonalServer.sln -c $Configuration --nologo
    if ($LASTEXITCODE -ne 0) { throw 'The build failed.' }
    if (-not $SkipTests) {
        dotnet test tests/PersonalServer.Tests -c $Configuration --no-build --nologo
        if ($LASTEXITCODE -ne 0) { throw 'A test failed.' }
    }
    if ($Publish) { & "$PSScriptRoot\publish.ps1" -Configuration $Configuration }
}
finally { Pop-Location }
