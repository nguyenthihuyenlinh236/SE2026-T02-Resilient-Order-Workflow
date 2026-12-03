#!/usr/bin/env bash
# Runs only in a disposable GitHub-hosted runner, never against a developer database.
set -Eeuo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
: "${GITHUB_RUN_ID:?CI runner required}"
: "${GITHUB_RUN_ATTEMPT:?CI run attempt required}"
: "${RUNNER_TEMP:?CI runner temp directory required}"
: "${CD_IMAGE_PREFIX:?image prefix required}"
: "${CD_IMAGE_TAG:?image tag required}"
[[ "$GITHUB_RUN_ID" =~ ^[0-9]+$ && "$GITHUB_RUN_ATTEMPT" =~ ^[0-9]+$ ]]
[[ "$CD_IMAGE_TAG" =~ ^[0-9a-f]{40}$ && "$CD_IMAGE_TAG" == "$(git rev-parse HEAD)" ]]
project="app08-cd-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}"
stage="$(mktemp -d "$RUNNER_TEMP/app08-images.XXXXXX")"
compose=(docker compose --env-file .env.example -p "$project" -f docker-compose.yml -f infra/cd/compose.backend.yml)
cleanup() {
  local status=$?
  trap - EXIT
  if (( status != 0 )); then
    "${compose[@]}" ps -a || true
    "${compose[@]}" logs --no-color --tail=150 || true
  fi
  # Only the isolated CI project created by this run is removed.
  "${compose[@]}" down --volumes --remove-orphans || {
    if (( status == 0 )); then status=1; fi
  }
  rm -rf -- "$stage"
  exit "$status"
}
trap cleanup EXIT

mvn -B clean verify
for service in order-service inventory-service payment-service; do
  mapfile -t jars < <(find "$service/target" -maxdepth 1 -type f -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar')
  if (( ${#jars[@]} != 1 )); then
    echo "Expected exactly one executable JAR for $service; found ${#jars[@]}" >&2
    exit 1
  fi
  jar tf "${jars[0]}" > "$stage/jar-contents.txt"
  grep -q '^BOOT-INF/' "$stage/jar-contents.txt"
  mkdir -p "$stage/$service"
  cp "${jars[0]}" "$stage/$service/app.jar"
  docker build --pull -f infra/cd/Dockerfile \
    --label "org.opencontainers.image.source=https://github.com/$GITHUB_REPOSITORY" \
    --label "org.opencontainers.image.revision=$CD_IMAGE_TAG" \
    --tag "$CD_IMAGE_PREFIX-$service:$CD_IMAGE_TAG" "$stage/$service"
done

"${compose[@]}" config --quiet
"${compose[@]}" up -d --wait --wait-timeout 180
for port in 8081 8082 8083; do
  deadline=$((SECONDS + 120))
  until curl --fail --silent --max-time 5 "http://127.0.0.1:$port/actuator/health" | jq -e '.status == "UP"' >/dev/null; do
    if (( SECONDS >= deadline )); then
      echo "Health check timed out on port $port" >&2
      exit 1
    fi
    sleep 3
  done
  echo "HTTP health UP: $port"
done
echo "Three backend containers passed infrastructure/health smoke checks at $CD_IMAGE_TAG."
echo "This is not HP1/HP2 business acceptance."
