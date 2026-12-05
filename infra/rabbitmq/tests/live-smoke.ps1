$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath '.env')) {
    throw 'Create .env from .env.example and set the required RabbitMQ values first.'
}
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    throw 'Docker CLI is required for the live RabbitMQ smoke check.'
}

function Get-FreeTcpPort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $listener.Start()
    try { return $listener.LocalEndpoint.Port } finally { $listener.Stop() }
}

function Wait-ForPersistentMarker([string]$projectName, [string]$stage) {
    for ($attempt = 0; $attempt -lt 12; $attempt++) {
        docker compose --project-name $projectName --env-file .env exec -T rabbitmq-topology python /app/topology.py assert-persistent-message *> $null
        if ($LASTEXITCODE -eq 0) {
            Write-Host "PASS: persistent marker visible in queue $stage."
            return
        }
        Start-Sleep -Seconds 1
    }
    docker compose --project-name $projectName --env-file .env exec -T rabbitmq-topology python /app/topology.py assert-persistent-message
    throw "Persistent marker did not become visible in queue $stage within 12 seconds."
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$previousRabbitPort = $env:RABBITMQ_PORT
$previousManagementPort = $env:RABBITMQ_MANAGEMENT_PORT
$previousPublisherUsername = $env:RABBITMQ_PUBLISHER_USERNAME
$previousPublisherPassword = $env:RABBITMQ_PUBLISHER_PASSWORD
$env:RABBITMQ_PORT = [string](Get-FreeTcpPort)
$env:RABBITMQ_MANAGEMENT_PORT = [string](Get-FreeTcpPort)
$project = 'row62-smoke-' + [guid]::NewGuid().ToString('N')
Write-Host "Using isolated Compose project $project; its resources will be removed after the smoke run."

Push-Location $repoRoot
$composeStarted = $false
$cleanupFailed = $false
$smokeFailure = $null
try {
    $existingContainers = & docker ps -aq --filter "label=com.docker.compose.project=$project"
    if ($LASTEXITCODE -ne 0) { throw 'Could not inspect Docker containers before starting smoke resources.' }
    $existingNetworks = & docker network ls -q --filter "label=com.docker.compose.project=$project"
    if ($LASTEXITCODE -ne 0) { throw 'Could not inspect Docker networks before starting smoke resources.' }
    $existingVolumes = & docker volume ls -q --filter "label=com.docker.compose.project=$project"
    if ($LASTEXITCODE -ne 0) { throw 'Could not inspect Docker volumes before starting smoke resources.' }
    $existingProjectResources = @($existingContainers) + @($existingNetworks) + @($existingVolumes)
    $existingProjectResources = @($existingProjectResources | Where-Object { -not [string]::IsNullOrWhiteSpace($_) })
    if ($existingProjectResources.Count -gt 0) {
        throw "Refusing to use project name $project because Compose-labeled resources already exist."
    }

    $composeStarted = $true
    docker compose --project-name $project --env-file .env up -d --wait --wait-timeout 180 rabbitmq rabbitmq-topology
    if ($LASTEXITCODE -ne 0) { throw 'RabbitMQ or topology readiness did not become healthy.' }

    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py provision
    if ($LASTEXITCODE -ne 0) { throw 'First provisioning pass failed.' }
    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py provision
    if ($LASTEXITCODE -ne 0) { throw 'Second idempotency pass failed.' }
    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py check
    if ($LASTEXITCODE -ne 0) { throw 'Exact topology or permission verification failed.' }

    $network = "${project}_default"
    $networkOwner = & docker network inspect $network --format '{{ index .Labels "com.docker.compose.project" }}'
    if ($LASTEXITCODE -ne 0 -or $networkOwner -ne $project) {
        throw 'Could not verify ownership of the isolated broker network for the publisher test.'
    }
    [string]$publisherUsername = & docker compose --project-name $project --env-file .env exec -T rabbitmq-topology printenv RABBITMQ_PUBLISHER_USERNAME
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the configured publisher username from the isolated topology service.' }
    $publisherUsername = $publisherUsername.Trim()
    [string]$publisherPassword = & docker compose --project-name $project --env-file .env exec -T rabbitmq-topology printenv RABBITMQ_PUBLISHER_PASSWORD
    if ($LASTEXITCODE -ne 0) { throw 'Could not read the configured publisher credential from the isolated topology service.' }
    $publisherPassword = $publisherPassword.Trim()
    $env:RABBITMQ_PUBLISHER_USERNAME = $publisherUsername
    $env:RABBITMQ_PUBLISHER_PASSWORD = $publisherPassword
    $markerPath = Join-Path $repoRoot 'infra/rabbitmq/tests/publish_marker.py'
    $requirementsPath = Join-Path $repoRoot 'infra/rabbitmq/tests/requirements-live.txt'
    docker run --rm --network $network `
        -e RABBITMQ_HOST=rabbitmq `
        -e RABBITMQ_PUBLISHER_USERNAME `
        -e RABBITMQ_PUBLISHER_PASSWORD `
        -v "${markerPath}:/app/publish_marker.py:ro" `
        -v "${requirementsPath}:/app/requirements-live.txt:ro" `
        python:3.13-alpine@sha256:2d9aefe2fef018a7eb2c13064c89c71929800fd2e5dccdbf52ea5da5bb8d929a `
        sh -ec 'pip install --no-cache-dir -r /app/requirements-live.txt && python /app/publish_marker.py'
    if ($LASTEXITCODE -ne 0) { throw 'Publisher could not route a persistent marker.' }
    Wait-ForPersistentMarker $project 'before restart'
    docker compose --project-name $project --env-file .env restart rabbitmq
    if ($LASTEXITCODE -ne 0) { throw 'RabbitMQ restart failed.' }
    docker compose --project-name $project --env-file .env up -d --wait --wait-timeout 180 rabbitmq rabbitmq-topology
    if ($LASTEXITCODE -ne 0) { throw 'Broker and topology did not recover healthy after restart.' }
    Wait-ForPersistentMarker $project 'after restart'

    docker compose --project-name $project --env-file .env exec -T -e RABBITMQ_ALLOW_TEST_MUTATIONS=1 rabbitmq-topology python /app/topology.py inject-unexpected-binding
    if ($LASTEXITCODE -ne 0) { throw 'Could not prepare the isolated invalid-binding readiness check.' }
    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py check
    if ($LASTEXITCODE -eq 0) { throw 'Readiness incorrectly accepted an unexpected binding.' }

    Write-Host "PASS: provisioning repeat, publisher access, volume restart persistence, and fail-closed binding check."
} catch {
    $smokeFailure = $_
}
finally {
    if ($composeStarted) {
        # The GUID project name and Compose labels scope removal to this smoke run only.
        try {
            $logDirectory = if (-not [string]::IsNullOrWhiteSpace($env:ISSUE62_SMOKE_LOG_DIR)) {
                $env:ISSUE62_SMOKE_LOG_DIR
            } elseif ([string]::IsNullOrWhiteSpace($env:RUNNER_TEMP)) {
                [System.IO.Path]::GetTempPath()
            } else {
                $env:RUNNER_TEMP
            }
            New-Item -ItemType Directory -Force -Path $logDirectory | Out-Null
            $logPath = Join-Path $logDirectory "$project-compose.log"
            $composeLogs = & docker compose --project-name $project --env-file .env logs --no-color 2>&1
            $logsExitCode = $LASTEXITCODE
            $composeLogs | Set-Content -LiteralPath $logPath -Encoding UTF8
            Write-Host ($composeLogs -join [Environment]::NewLine)
            if ($logsExitCode -eq 0) {
                Write-Host "Saved isolated Compose logs to $logPath"
            } else {
                Write-Warning "Compose log collection failed for isolated project $project."
            }
        } catch {
            Write-Warning "Could not save Compose logs for isolated project ${project}: $_"
        }
        try {
            docker compose --project-name $project --env-file .env down --remove-orphans --volumes --timeout 30
            if ($LASTEXITCODE -ne 0) {
                $cleanupFailed = $true
                Write-Warning "Could not fully clean isolated Compose project $project."
            } else {
                Write-Host "Removed containers, network, and named volumes for isolated project $project."
            }
        } catch {
            $cleanupFailed = $true
            Write-Warning "Could not fully clean isolated Compose project ${project}: $_"
        }
    }
    Pop-Location
    if ($null -eq $previousRabbitPort) { Remove-Item Env:RABBITMQ_PORT -ErrorAction SilentlyContinue } else { $env:RABBITMQ_PORT = $previousRabbitPort }
    if ($null -eq $previousManagementPort) { Remove-Item Env:RABBITMQ_MANAGEMENT_PORT -ErrorAction SilentlyContinue } else { $env:RABBITMQ_MANAGEMENT_PORT = $previousManagementPort }
    if ($null -eq $previousPublisherUsername) { Remove-Item Env:RABBITMQ_PUBLISHER_USERNAME -ErrorAction SilentlyContinue } else { $env:RABBITMQ_PUBLISHER_USERNAME = $previousPublisherUsername }
    if ($null -eq $previousPublisherPassword) { Remove-Item Env:RABBITMQ_PUBLISHER_PASSWORD -ErrorAction SilentlyContinue } else { $env:RABBITMQ_PUBLISHER_PASSWORD = $previousPublisherPassword }
}
if ($null -ne $smokeFailure) { throw $smokeFailure }
if ($cleanupFailed) { throw "Smoke passed, but isolated Compose cleanup failed for project $project." }
exit 0
