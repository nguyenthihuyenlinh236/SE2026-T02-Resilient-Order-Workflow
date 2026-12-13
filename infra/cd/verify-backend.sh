#!/usr/bin/env bash
# Disposable runner only. No registry credentials or release actions.
set -Eeuo pipefail

services=(order-service inventory-service payment-service)
ports=(8081 8082 8083)
images=()
started=false
phase=preflight

compose() {
  # Ignore workstation .env and inherited application/Compose overrides.
  env -i PATH="$PATH" HOME="$HOME" docker compose --env-file "$stage/compose.env" \
    -p "$project" -f docker-compose.yml -f infra/cd/compose.backend.yml "$@"
}

prepare_project() {
  local key
  {
    printf 'CD_IMAGE_PREFIX=%s\nCD_IMAGE_TAG=%s\n' "$project" "$revision"
    echo POSTGRES_USER=workflow
    echo RABBITMQ_NODE_HOSTNAME=cp1-broker
    echo RABBITMQ_ADMIN_USERNAME=cp1-admin
    echo RABBITMQ_PUBLISHER_USERNAME=order-outbox-publisher
    echo RABBITMQ_QUEUE_MAX_LENGTH_BYTES=1048576
    for key in POSTGRES NOTIFICATION_DB NOTIFICATION_MIGRATION RABBITMQ_ADMIN RABBITMQ_PUBLISHER RABBITMQ_CONSUMER; do
      printf '%s_PASSWORD=' "$key"
      openssl rand -hex 24
    done
  } > "$stage/compose.env"
  compose config --quiet
  compose config --format json | jq -e '
    (.services.postgres.ports // [] | length == 0) and
    (.services.rabbitmq.ports // [] | length == 0) and
    ([.services[] | .ports[]?] | length == 3 and all(.host_ip == "127.0.0.1" and (.published // "") == ""))
  ' >/dev/null
}

resources() {
  local filter="label=com.docker.compose.project=$project"
  docker ps -aq --filter "$filter" || return 1
  docker network ls -q --filter "$filter" || return 1
  docker volume ls -q --filter "$filter" || return 1
}

diagnostics() {
  local id
  # Only state fields and known failure categories, never raw logs or health bodies.
  for id in $(compose ps -aq); do
    docker inspect --format '{{.Name}} state={{.State.Status}} exit={{.State.ExitCode}} {{if .State.Health}}health={{.State.Health.Status}}{{end}}' "$id"
    timeout 5 docker logs --tail 80 "$id" 2>&1 |
      grep -Eo 'APPLICATION FAILED TO START|FlywayValidateException|Connection refused|OutOfMemoryError|ACCESS_REFUSED|UnknownHostException|PSQLException|BindException|Unable to access jarfile|UnsupportedClassVersionError|Permission denied|Invalid or corrupt jarfile' |
      sort -u
  done
}

cleanup() {
  local rc=$? failure=0 image left
  trap - EXIT
  set +e
  if (( rc != 0 )); then
    echo "CP1 failed: $phase (exit $rc)" >&2
    if $started; then diagnostics >&2; fi
  fi
  if $started; then
    compose down --volumes --timeout 10 || failure=1
    left=$(resources) || failure=1
    [[ -z "$left" ]] || failure=1
  fi
  for image in "${images[@]}"; do
    if docker image inspect "$image" >/dev/null 2>&1; then
      docker image rm "$image" >/dev/null || failure=1
    fi
  done
  rm -rf -- "$stage" || failure=1
  echo "CP1 cleanup project=$project errors=$failure"
  if (( rc != 0 )); then exit "$rc"; fi
  exit "$failure"
}

build_image() {
  local service=$1 artifact context checksum image
  phase="validate JAR $service"
  artifact="$service/target/$service-0.0.1-SNAPSHOT.jar"
  context="$stage/$service"
  [[ -s "$artifact" && ! -L "$artifact" ]]
  mkdir "$context"
  cp "$artifact" "$context/app.jar"
  checksum=$(sha256sum "$artifact" | cut -d' ' -f1)
  python3 - "$service" "$context/app.jar" <<'PY'
import sys, zipfile
service = sys.argv[1].removesuffix("-service")
start = f"com.example.orderworkflow.{service}.{service.title()}ServiceApplication"
loader = "org.springframework.boot.loader.launch.JarLauncher"
with zipfile.ZipFile(sys.argv[2]) as jar:
    manifest = jar.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "").splitlines()
    for field in ("Main-Class: " + loader, "Start-Class: " + start):
        if field not in manifest:
            sys.exit("Unexpected Spring Boot manifest for " + service)
    jar.getinfo(loader.replace(".", "/") + ".class")
    jar.getinfo("BOOT-INF/classes/" + start.replace(".", "/") + ".class")
    if jar.testzip() is not None:
        sys.exit("Corrupt JAR for " + service)
PY
  echo "Verified $artifact sha256=$checksum"
  phase="docker build $service"
  image="$project-$service:$revision"
  images+=("$image")
  docker build --pull --label "org.opencontainers.image.revision=$revision" \
    --label "app08.jar.sha256=$checksum" -f infra/cd/Dockerfile -t "$image" "$context"
  docker image inspect --format 'Local image {{.Id}} user={{.Config.User}}' "$image"
  [[ $(docker image inspect --format '{{.Config.User}}' "$image") == 10001:10001 ]]
}

check_runtime() {
  local service=$1 image="$project-$1:$revision" id digest
  phase="runtime $service"
  id=$(compose ps -q "$service")
  [[ $(docker inspect -f '{{.Image}}' "$id") == "$(docker image inspect -f '{{.Id}}' "$image")" ]]
  digest=$(docker image inspect -f '{{index .Config.Labels "app08.jar.sha256"}}' "$image")
  docker exec "$id" sh -ec '
    test "$(id -u)" = 10001
    test -w /tmp
    echo "$1  /app.jar" | sha256sum -c -
    java -version 2>&1 | grep -E "version \"17[.]"
  ' sh "$digest"
  echo "$service verified uid=10001 java=17 jar=$digest"
}

await_health() {
  local deadline=$((SECONDS + 120)) i service address code ready state
  local -a ids addresses
  for i in "${!services[@]}"; do
    service=${services[i]}
    phase="resolve $service"
    ids[i]=$(compose ps -aq "$service")
    address=$(compose port "$service" "${ports[i]}")
    [[ $address =~ ^127\.0\.0\.1:[0-9]+$ ]]
    addresses[i]=$address
  done
  while :; do
    ready=true
    for i in "${!services[@]}"; do
      service=${services[i]}
      phase="health $service"
      state=$(docker inspect -f '{{.State.Status}}' "${ids[i]}")
      [[ $state == running ]] || { echo "$service state=$state" >&2; return 1; }
      code=$(curl --noproxy '*' --silent --max-time 3 --output "$stage/health" \
        -w '%{http_code}' "http://${addresses[i]}/actuator/health") || code=000
      if [[ $code != 200 ]] || ! jq -e --arg service "$service" '
          .status == "UP" and .components.db.status == "UP" and
          (if $service == "order-service" then .components.rabbit.status == "UP"
           else (.components | has("rabbit") | not) end)' "$stage/health" >/dev/null 2>&1; then
        ready=false
        if (( SECONDS >= deadline )); then
          echo "Timeout $service HTTP=$code, expected UP with required components" >&2
          return 1
        fi
      fi
    done
    if $ready; then
      for service in "${services[@]}"; do echo "$service HTTP 200 health=UP db=UP"; done
      echo "order-service rabbit=UP"
      return
    fi
    sleep 2
  done
}

main() {
  cd "$(dirname "${BASH_SOURCE[0]}")/../.."
  local service existing
  revision=$(git rev-parse HEAD)
  [[ $revision == "${GITHUB_SHA:-$revision}" ]]
  [[ -z $(git status --porcelain --untracked-files=normal) ]]
  project="app08-cd-${GITHUB_RUN_ID:-local}-${GITHUB_RUN_ATTEMPT:-1}-$(openssl rand -hex 8)"
  stage=$(mktemp -d "${RUNNER_TEMP:-/tmp}/app08-images.XXXXXXXX")
  trap cleanup EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  echo "CP1 revision=$revision project=$project"
  prepare_project
  phase="Maven clean verify"
  # Retain only test totals and safe case markers. Preserve Maven's exit code via pipefail.
  mvn -B clean verify 2>&1 | awk '
    /^\[INFO\] (Building [a-zA-Z0-9_-]+ |Tests run: [0-9]+, Failures: [0-9]+, Errors: [0-9]+, Skipped: [0-9]+$|BUILD (SUCCESS|FAILURE)$)/ ||
    /^C08 (FAILED|EXPIRED|CONFIRMED) provider=/ {print; fflush()}
    /^\[ERROR\]/ && errors++ < 10 {print "Maven error at output line " NR " (see Maven CI for test report)"}
  '
  [[ $(git rev-parse HEAD) == "$revision" ]]
  git diff --exit-code --quiet HEAD
  for service in "${services[@]}"; do build_image "$service"; done
  phase="Compose startup"
  existing=$(resources)
  [[ -z "$existing" ]]
  started=true
  compose up -d --wait --wait-timeout 180
  for service in "${services[@]}"; do check_runtime "$service"; done
  await_health
  echo "CP1 health smoke passed at $revision (no publish, no HP1/HP2 claim)."
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then main; fi
