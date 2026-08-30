#requires -Version 7.0

[CmdletBinding()]
param(
    [string] $ProjectRoot = (Get-Location).Path
)

$ErrorActionPreference = 'Stop'

$RepoOwner = 'new-silvermoon'
$RepoName  = 'awesome-android-agent-skills'
$Branch    = 'main'

$Destination = Join-Path $ProjectRoot '.claude/skills'
$TempRoot    = Join-Path ([System.IO.Path]::GetTempPath()) (
    "$RepoName-" + [Guid]::NewGuid().ToString('N')
)

$ZipPath     = Join-Path $TempRoot 'repo.zip'
$ExtractPath = Join-Path $TempRoot 'extract'

try {
    New-Item -ItemType Directory -Path $TempRoot -Force | Out-Null

    $archiveUrl = "https://github.com/$RepoOwner/$RepoName/archive/refs/heads/$Branch.zip"

    Write-Host "Downloading latest skills from $RepoOwner/$RepoName..."

    Invoke-WebRequest `
        -Uri $archiveUrl `
        -OutFile $ZipPath `
        -UseBasicParsing

    Microsoft.PowerShell.Archive\Expand-Archive `
        -Path $ZipPath `
        -DestinationPath $ExtractPath `
        -Force

    $Source = Join-Path `
        $ExtractPath `
        "$RepoName-$Branch/.github/skills"

    if (-not (Test-Path -LiteralPath $Source -PathType Container)) {
        throw "Expected skills directory was not found in the downloaded repository: $Source"
    }

    # Make each run an exact refresh rather than merging stale files.
    if (Test-Path -LiteralPath $Destination) {
        Remove-Item `
            -LiteralPath $Destination `
            -Recurse `
            -Force
    }

    New-Item `
        -ItemType Directory `
        -Path (Split-Path $Destination -Parent) `
        -Force |
        Out-Null

    Copy-Item `
        -LiteralPath $Source `
        -Destination $Destination `
        -Recurse `
        -Force

    Write-Host "Updated: $Destination"
}
finally {
    if (Test-Path -LiteralPath $TempRoot) {
        Remove-Item `
            -LiteralPath $TempRoot `
            -Recurse `
            -Force `
            -ErrorAction SilentlyContinue
    }
}