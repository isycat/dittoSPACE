<#
.SYNOPSIS
  Build and push the dittoSPACE Kotlin/Native Cloud Run image locally via Docker BuildKit ($0 Cloud Build).
.DESCRIPTION
  Reads gcp_project and region from ~/.dittospace/deploy.yaml (or -DeployFile), builds Dockerfile.kotlin
  locally using persistent BuildKit cache mounts for Gradle and Kotlin/Native, authenticates to Artifact
  Registry via a short-lived gcloud token on stdin (no credentials stored on disk), and pushes the ~25 MB
  runtime image. Optionally deploys a zero-traffic tagged Cloud Run revision (--max-instances=1).
.EXAMPLE
  .\deploy\local-build.ps1
  .\deploy\local-build.ps1 -Deploy
  .\deploy\local-build.ps1 -SkipTests -Deploy
#>
[CmdletBinding()]
param(
    [string]$DeployFile = $(if ($env:DS_DEPLOY_FILE) { $env:DS_DEPLOY_FILE } else { Join-Path $HOME ".dittospace\deploy.yaml" }),
    [string]$ImageName = "dittospace-kotlin",
    [string]$Tag = "latest",
    [int]$Workers = 6,
    [switch]$SkipTests,
    [switch]$NoPush,
    [switch]$Deploy,
    [string]$ServiceName = "dittospace",
    [string]$RevisionTag = "kotlin",
    [string]$Memory = "256Mi"
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $DeployFile)) {
    throw "Deploy settings file not found: $DeployFile (copy deploy/deploy.example.yaml there and fill it in)"
}

$settings = @{}
foreach ($line in Get-Content -LiteralPath $DeployFile) {
    if ($line -match '^\s*([A-Za-z0-9_]+)\s*:\s*"?([^"#]*?)"?\s*(?:#.*)?$') {
        $settings[$matches[1]] = $matches[2].Trim()
    }
}

$project = $settings["gcp_project"]
$region = $settings["region"]
if (-not $project -or -not $region) {
    throw "gcp_project and region must be set in $DeployFile"
}

$null = & docker info --format '{{.ServerVersion}}' 2>$null
if ($LASTEXITCODE -ne 0) {
    throw "Docker daemon is not running. Start Docker Desktop first, then re-run this script."
}

$aiEnabled = $settings["ai_enabled"]
if ($Deploy -and -not $aiEnabled) {
    Write-Warning "ai_enabled is not set in ${DeployFile}: the service keeps its DS_AI_ENABLED, and without one the AI module is off."
}

$searchEngines = $settings["search_engines"]

$repoRoot = Split-Path -Parent $PSScriptRoot
$registry = "$region-docker.pkg.dev"
$imageRef = "$registry/$project/cloud-run-source-deploy/${ImageName}:${Tag}"
$runTestsArg = if ($SkipTests) { "false" } else { "true" }

Push-Location $repoRoot
try {
    $env:DOCKER_BUILDKIT = "1"
    Write-Host "Building $imageRef locally (BuildKit cached, workers=$Workers, runTests=$runTestsArg)..."
    & docker build `
        -f Dockerfile.kotlin `
        --build-arg "GRADLE_WORKERS=$Workers" `
        --build-arg "RUN_TESTS=$runTestsArg" `
        -t $imageRef `
        .
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    if ($NoPush) {
        Write-Host "Built locally (skipped push due to -NoPush): $imageRef"
        return
    }

    Write-Host "Authenticating Docker to $registry via short-lived gcloud token..."
    $loggedIn = $false
    try {
        & cmd /c "gcloud auth print-access-token --quiet | docker login -u oauth2accesstoken --password-stdin https://$registry"
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        $loggedIn = $true

        Write-Host "Pushing $imageRef..."
        & docker push $imageRef
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    finally {
        if ($loggedIn) {
            $null = & docker logout "https://$registry" 2>$null
        }
    }

    $digestRef = (& docker inspect --format='{{index .RepoDigests 0}}' $imageRef).Trim()
    Write-Host "Pushed: $digestRef"

    if ($Deploy) {
        $deployImage = if ($digestRef) { $digestRef } else { $imageRef }
        Write-Host "Deploying zero-traffic revision to Cloud Run ($ServiceName, max-instances=1, memory=$Memory)..."
        $envArgs = @()
        if ($aiEnabled) { $envArgs += "--update-env-vars=DS_AI_ENABLED=$aiEnabled" }
        if ($searchEngines) { $envArgs += "--update-env-vars=DS_SEARCH_ENGINES=$searchEngines" }
        & gcloud run deploy $ServiceName `
            --project=$project `
            --region=$region `
            --image=$deployImage `
            --no-traffic `
            --tag=$RevisionTag `
            --memory=$Memory `
            --max-instances=1 `
            @envArgs
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
}
finally {
    Pop-Location
}
