# Makes and copies the key that signs companion releases. The key itself is never shown; the public half may be.
#
#   release-key.ps1 -Create       once: makes the key and saves it in Windows Credential Manager
#   release-key.ps1 -PublicKey    prints the public half
#   release-key.ps1 -ToGoogle     copies the key to Secret Manager, in the project from deploy.yaml
#   release-key.ps1 -ToClipboard  puts it on the clipboard for a password manager, and clears it after two minutes
#   release-key.ps1 -FromGoogle   restores the key on this PC from Secret Manager
#   release-key.ps1 -FromPrompt   restores it from a password manager: paste it at the hidden prompt
#
# Losing every copy means that everyone installs the next companion by hand. Anyone who has the key can sign a build
# that every companion accepts.
param(
    [switch]$Create, [switch]$PublicKey, [switch]$ToGoogle, [switch]$ToClipboard,
    [switch]$FromGoogle, [switch]$FromPrompt,
    [string]$DeployFile = $(if ($env:DS_DEPLOY_FILE) { $env:DS_DEPLOY_FILE } else { Join-Path $HOME '.dittospace/deploy.yaml' })
)
$ErrorActionPreference = 'Stop'
Set-Location (Join-Path $PSScriptRoot '../..')
. (Join-Path $PSScriptRoot 'release-key-store.ps1')

$secretName = 'dittospace-companion-release-key'
# The .cmd passes stdin on; the .ps1 that PowerShell would pick may not.
$gcloud = if ($env:OS -eq 'Windows_NT') { 'gcloud.cmd' } else { 'gcloud' }

function Assert-Ok([string]$What) {
    if ($LASTEXITCODE -ne 0) { throw "$What failed ($LASTEXITCODE)" }
}

function Get-Setting([string]$Name) {
    $line = Get-Content -LiteralPath $DeployFile | Where-Object { $_ -match "^\s*${Name}\s*:" } | Select-Object -First 1
    $value = ("$line" -replace '^[^:]*:', '' -replace '#.*$', '').Trim().Trim('"')
    if (-not $value) { throw "$Name is not set in $DeployFile" }
    $value
}

function Save-NewKey([string]$Key) {
    if (Find-ReleaseKey) { throw 'this PC already has a release key' }
    $public = Get-ReleasePublicKey $Key
    Save-ReleaseKey $Key
    if ((Get-ReleasePublicKey (Read-ReleaseKey)) -ne $public) { throw 'the saved key cannot be read back' }
    "saved in Windows Credential Manager; public half: $public"
}

if ($Create) {
    if (Find-ReleaseKey) { throw 'this PC already has a release key' }
    Save-NewKey "$(Invoke-ReleaseSign '' new-key)".Trim()
}

if ($PublicKey) { Get-ReleasePublicKey (Read-ReleaseKey) }

if ($ToGoogle) {
    $project = Get-Setting 'gcp_project'
    $region = Get-Setting 'region'
    # The server must not be able to read the key: whoever took over the server could then sign releases.
    $server = "serviceAccount:dittospace-run@$project.iam.gserviceaccount.com"
    $roles = & $gcloud projects get-iam-policy $project --flatten=bindings '--format=value(bindings.role)' "--filter=bindings.members=$server"
    Assert-Ok 'reading the project roles'
    $open = @($roles | Where-Object { $_ -match 'secretmanager|roles/(owner|admin)$' })
    if ($open) { throw "the server's account can read every secret in $project ($($open -join ', ')); narrow that first" }

    $key = Read-ReleaseKey
    $key | & $gcloud secrets create $secretName --project=$project --replication-policy=user-managed --locations=$region --data-file=-
    Assert-Ok 'saving the key in Secret Manager'
    $copy = "$(& $gcloud secrets versions access latest --secret=$secretName --project=$project)".Trim()
    Assert-Ok 'reading the key back'
    if ($copy -cne $key) { throw 'Secret Manager holds a different key' }
    "saved in Secret Manager as $secretName, which the server's account cannot read"
}

if ($ToClipboard) {
    Add-Type -AssemblyName System.Windows.Forms
    $key = Read-ReleaseKey
    $data = New-Object Windows.Forms.DataObject
    $data.SetText($key)
    # These keep it out of the clipboard history (Win+V) and out of clipboard sync.
    foreach ($format in 'ExcludeClipboardContentFromMonitorProcessing', 'CanIncludeInClipboardHistory', 'CanUploadToCloudClipboard') {
        $data.SetData($format, (New-Object IO.MemoryStream (, [byte[]](0, 0, 0, 0))))
    }
    [Windows.Forms.Clipboard]::SetDataObject($data, $true)
    'on the clipboard for two minutes'
    try { Start-Sleep -Seconds 120 } finally {
        if ([Windows.Forms.Clipboard]::GetText() -ceq $key) { [Windows.Forms.Clipboard]::Clear() }
    }
}

if ($FromGoogle) {
    $key = "$(& $gcloud secrets versions access latest --secret=$secretName "--project=$(Get-Setting 'gcp_project')")".Trim()
    Assert-Ok 'reading the key from Secret Manager'
    Save-NewKey $key
}

if ($FromPrompt) {
    $typed = Read-Host 'Release key' -AsSecureString
    Save-NewKey (New-Object Net.NetworkCredential '', $typed).Password.Trim()
}
