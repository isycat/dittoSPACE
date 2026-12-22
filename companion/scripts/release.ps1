# Publishes a companion build that installed companions pick up when Restart is clicked.
#
#   release.ps1 -Bucket <bucket>/<prefix>/     builds origin/dev and uploads it
param([Parameter(Mandatory)][string]$Bucket)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '..\..')

function Invoke-Checked([scriptblock]$Command) {
    & $Command
    if ($LASTEXITCODE -ne 0) { throw "failed ($LASTEXITCODE): $Command" }
}

if ($Bucket -notmatch '^[a-z0-9._-]+/([^/]+/)+$') { throw 'pass -Bucket <bucket>/<prefix>/' }
Invoke-Checked { git fetch --quiet origin dev }
if (git status --porcelain) { throw 'commit or remove local changes first' }
if ((git rev-parse HEAD) -ne (git rev-parse origin/dev)) { throw 'check out origin/dev first' }

Invoke-Checked { .\gradlew.bat --no-daemon :web:jsBrowserDistribution }
Invoke-Checked { .\gradlew.bat --no-daemon :companion:mingwX64Test :companion:linkReleaseExecutableMingwX64 }

$exe = 'companion\build\bin\mingwX64\releaseExecutable\dittospace-companion.exe'
$build = [long](git log -1 --format=%ct)
$manifest = @{
    version = "$(git rev-parse --short HEAD)"
    build = $build
    files = @{ 'windows-amd64' = @{
        name = "$build/dittospace-companion.exe"
        sha256 = (Get-FileHash $exe -Algorithm SHA256).Hash.ToLowerInvariant()
        size = (Get-Item $exe).Length
    } }
} | ConvertTo-Json -Compress -Depth 5

$out = 'companion\build\release'
New-Item -ItemType Directory -Force $out | Out-Null
[IO.File]::WriteAllText("$PWD\$out\latest.json", $manifest)
# The manifest goes last, so that it never names a file that is not there yet.
Invoke-Checked { gcloud storage cp $exe "gs://$Bucket$build/dittospace-companion.exe" }
Invoke-Checked { gcloud storage cp "$out\latest.json" "gs://${Bucket}latest.json" }
"published build $build"
