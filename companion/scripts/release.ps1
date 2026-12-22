# Publishes a companion build that installed companions pick up when Restart is clicked.
#
#   release.ps1 -CreateKey        once: makes the signing key and prints the public half for Updater.kt
#   release.ps1 -PublicKey        prints the public half again
#   release.ps1 -Bucket <bucket>/<prefix>/
#                                 builds origin/dev, signs it and uploads it
#
# The private key is a non-exportable P-256 key in this user's Windows key store. It is never in a file.
# If it is lost, make a new one and install the next companion by hand.
param([switch]$CreateKey, [switch]$PublicKey, [string]$Bucket)
$ErrorActionPreference = 'Stop'
$keyName = 'dittoSPACE companion releases'
Set-Location (Join-Path $PSScriptRoot '..\..')

function Invoke-Checked([scriptblock]$Command) {
    & $Command
    if ($LASTEXITCODE -ne 0) { throw "failed ($LASTEXITCODE): $Command" }
}

function Get-PublicKeyHex([Security.Cryptography.CngKey]$Key) {
    # An ECC public blob is an 8-byte header followed by x and y.
    $blob = $Key.Export([Security.Cryptography.CngKeyBlobFormat]::EccPublicBlob)
    -join ($blob[8..71] | ForEach-Object { $_.ToString('x2') })
}

if ($CreateKey) {
    if ([Security.Cryptography.CngKey]::Exists($keyName)) { throw "the key '$keyName' already exists" }
    Get-PublicKeyHex ([Security.Cryptography.CngKey]::Create([Security.Cryptography.CngAlgorithm]::ECDsaP256, $keyName))
    return
}
$key = [Security.Cryptography.CngKey]::Open($keyName)
$publicHex = Get-PublicKeyHex $key
if ($PublicKey) { $publicHex; return }

if ($Bucket -notmatch '^[a-z0-9._-]+/([^/]+/)+$') { throw 'pass -Bucket <bucket>/<prefix>/' }
if (-not (Select-String -Quiet -SimpleMatch $publicHex 'companion\src\commonMain\kotlin\space\ditto\companion\Updater.kt')) {
    throw 'Updater.kt does not hold the public half of this key'
}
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
$bytes = [Text.Encoding]::UTF8.GetBytes($manifest)
$signer = New-Object Security.Cryptography.ECDsaCng $key
$signature = [Convert]::ToBase64String($signer.SignData($bytes, [Security.Cryptography.HashAlgorithmName]::SHA256))

$out = 'companion\build\release'
New-Item -ItemType Directory -Force $out | Out-Null
[IO.File]::WriteAllBytes("$PWD\$out\latest.json", $bytes)
[IO.File]::WriteAllText("$PWD\$out\latest.json.sig", $signature)
# The manifest goes last, so that it never names a file that is not there yet.
Invoke-Checked { gcloud storage cp $exe "gs://$Bucket$build/dittospace-companion.exe" }
Invoke-Checked { gcloud storage cp "$out\latest.json.sig" "gs://${Bucket}latest.json.sig" }
Invoke-Checked { gcloud storage cp "$out\latest.json" "gs://${Bucket}latest.json" }
"published build $build"
