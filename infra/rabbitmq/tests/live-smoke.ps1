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

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$previousRabbitPort = $env:RABBITMQ_PORT
$previousManagementPort = $env:RABBITMQ_MANAGEMENT_PORT
$env:RABBITMQ_PORT = [string](Get-FreeTcpPort)
$env:RABBITMQ_MANAGEMENT_PORT = [string](Get-FreeTcpPort)
$project = 'row62-smoke-' + [guid]::NewGuid().ToString('N')
Write-Host "Using isolated Compose project $project; its volume will be retained."

Push-Location $repoRoot
try {
    docker compose --project-name $project --env-file .env up -d --wait --wait-timeout 180 rabbitmq rabbitmq-topology
    if ($LASTEXITCODE -ne 0) { throw 'RabbitMQ or topology readiness did not become healthy.' }

    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py provision
    if ($LASTEXITCODE -ne 0) { throw 'First provisioning pass failed.' }
    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py provision
    if ($LASTEXITCODE -ne 0) { throw 'Second idempotency pass failed.' }
    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py check
    if ($LASTEXITCODE -ne 0) { throw 'Exact topology or permission verification failed.' }

    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py publish-marker
    if ($LASTEXITCODE -ne 0) { throw 'Publisher could not route a persistent marker.' }
    docker compose --project-name $project --env-file .env restart rabbitmq
    if ($LASTEXITCODE -ne 0) { throw 'RabbitMQ restart failed.' }
    docker compose --project-name $project --env-file .env up -d --wait --wait-timeout 180 rabbitmq rabbitmq-topology
    if ($LASTEXITCODE -ne 0) { throw 'Broker and topology did not recover healthy after restart.' }
    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py assert-persistent-message
    if ($LASTEXITCODE -ne 0) { throw 'Persistent message did not survive broker restart.' }

    docker compose --project-name $project --env-file .env exec -T -e RABBITMQ_ALLOW_TEST_MUTATIONS=1 rabbitmq-topology python /app/topology.py inject-unexpected-binding
    if ($LASTEXITCODE -ne 0) { throw 'Could not prepare the isolated invalid-binding readiness check.' }
    docker compose --project-name $project --env-file .env exec -T rabbitmq-topology python /app/topology.py check
    if ($LASTEXITCODE -eq 0) { throw 'Readiness incorrectly accepted an unexpected binding.' }

    Write-Host "PASS: provisioning repeat, publisher access, volume restart persistence, and fail-closed binding check."
    Write-Host "The isolated project and volume are intentionally retained: $project"
    Write-Host "Stop its containers later with: docker compose --project-name $project --env-file .env stop"
}
finally {
    Pop-Location
    if ($null -eq $previousRabbitPort) { Remove-Item Env:RABBITMQ_PORT -ErrorAction SilentlyContinue } else { $env:RABBITMQ_PORT = $previousRabbitPort }
    if ($null -eq $previousManagementPort) { Remove-Item Env:RABBITMQ_MANAGEMENT_PORT -ErrorAction SilentlyContinue } else { $env:RABBITMQ_MANAGEMENT_PORT = $previousManagementPort }
}
exit 0
