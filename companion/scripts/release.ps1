# Publishes a companion build that installed companions pick up when Restart is clicked.
#
#   release.ps1 -Bucket <bucket>/<prefix>/     builds origin/dev, signs it and uploads it
#
# The signing key comes from Windows Credential Manager; release-key.ps1 puts it there. The build gets only its
# public half.
param([Parameter(Mandatory)][string]$Bucket)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..\..')
. (Join-Path $PSScriptRoot 'release-key-store.ps1')

function Invoke-Checked([scriptblock]$Command) {
    & $Command
    if ($LASTEXITCODE -ne 0) { throw "failed ($LASTEXITCODE): $Command" }
}

if ($Bucket -notmatch '^[a-z0-9._-]+/([^/]+/)+$') { throw 'pass -Bucket <bucket>/<prefix>/' }
$public = Get-ReleasePublicKey (Read-ReleaseKey)
Invoke-Checked { git fetch --quiet origin dev }
if (git status --porcelain) { throw 'commit or remove local changes first' }
if ((git rev-parse HEAD) -ne (git rev-parse origin/dev)) { throw 'check out origin/dev first' }

Invoke-Checked { .\gradlew.bat --no-daemon :web:jsBrowserDistribution }
Invoke-Checked { .\gradlew.bat --no-daemon :companion:mingwX64Test :companion:linkReleaseExecutableMingwX64 "-PreleasePublicKey=$public" }

$exe = 'companion\build\bin\mingwX64\releaseExecutable\dittospace-companion.exe'
$build = [long](git log -1 --format=%ct)
$out = 'companion\build\release'
New-Item -ItemType Directory -Force $out | Out-Null
Invoke-ReleaseSign (Read-ReleaseKey) sign $exe "$(git rev-parse --short HEAD)" $build windows-amd64 $public "$out\latest.json"
# The manifest goes last, so that it never names a file that is not there yet.
Invoke-Checked { gcloud storage cp $exe "gs://$Bucket$build/dittospace-companion.exe" }
Invoke-Checked { gcloud storage cp "$out\latest.json" "gs://${Bucket}latest.json" }
"published build $build"
