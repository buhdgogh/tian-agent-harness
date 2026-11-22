param(
    [string]$ProjectRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\..')),
    [string]$DirectoryName = 'Tian-Agent-Harness-main',
    [switch]$BackendOnly
)
$ErrorActionPreference = 'Stop'
$renameRoot = [IO.Path]::GetFullPath($ProjectRoot).TrimEnd('\')
if (!(Test-Path -LiteralPath $renameRoot -PathType Container)) { throw 'Project root does not exist.' }
if ($DirectoryName -notmatch '^[A-Za-z0-9_-]+$') { throw 'DirectoryName must be a single directory name.' }
if (!(Test-Path -LiteralPath (Join-Path $renameRoot 'tian-agent-harness-client\package.json'))) {
    throw 'This is not the expected, already migrated Agent Harness project.'
}
$oldBackend = [IO.Path]::GetFullPath((Join-Path $renameRoot 'tian-ai-agent-backend'))
$newBackend = [IO.Path]::GetFullPath((Join-Path $renameRoot 'tian-agent-harness-backend'))
$parentDirectory = [IO.Path]::GetDirectoryName($renameRoot)
$destination = [IO.Path]::GetFullPath((Join-Path $parentDirectory $DirectoryName))
if (!$oldBackend.StartsWith($renameRoot+'\',[StringComparison]::OrdinalIgnoreCase) -or
        !$newBackend.StartsWith($renameRoot+'\',[StringComparison]::OrdinalIgnoreCase) -or
        [IO.Path]::GetDirectoryName($destination) -ne $parentDirectory) {
    throw 'Resolved rename target is outside the expected project location.'
}
# Release this PowerShell process's current-directory handle before renaming.
Set-Location -LiteralPath $parentDirectory
if (Test-Path -LiteralPath $oldBackend) {
    if (Test-Path -LiteralPath $newBackend) { throw 'Both backend directories exist; refusing to overwrite either.' }
    try { Rename-Item -LiteralPath $oldBackend -NewName 'tian-agent-harness-backend' }
    catch { throw "Backend directory is still open in another process. Stop the backend and close IDE/terminal sessions using it, then rerun. $($_.Exception.Message)" }
}
if (!$BackendOnly -and $renameRoot -ne $destination) {
    if (Test-Path -LiteralPath $destination) { throw 'Destination project directory already exists; refusing to overwrite.' }
    try { Rename-Item -LiteralPath $renameRoot -NewName $DirectoryName }
    catch { throw "Backend rename completed, but the outer workspace is still open. Close applications using the project and rerun this script from its new backend path. $($_.Exception.Message)" }
}
$actualRoot = if ($BackendOnly) {$renameRoot} else {$destination}
Write-Output "Project: $actualRoot"
Write-Output "Backend: $(Join-Path $actualRoot 'tian-agent-harness-backend')"
