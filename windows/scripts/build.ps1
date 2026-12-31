<#
# Builds the Windows solution and optionally publishes it.
# Run from any directory. Needs the .NET 10 SDK.
#>
param(
    [ValidateSet('Debug', 'Release')] [string] $Configuration = 'Release',
    [switch] $Publish
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {
    Write-Host "dotnet $(dotnet --version)"
    dotnet build PersonalServer.sln -c $Configuration --nologo
    if ($LASTEXITCODE -ne 0) { throw 'The build failed.' }
    if ($Publish) { & "$PSScriptRoot\publish.ps1" -Configuration $Configuration }
}
finally { Pop-Location }
