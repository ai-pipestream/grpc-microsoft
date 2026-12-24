#!/usr/bin/env bash
# Runs the core, the OKF sink and this connector in the core's docker compose
# stack, and MicrosoftLiveStackIT against them: Extract passes over the test
# site and the OKF bundle they leave. Reads the tenant only, unless
# MICROSOFT_LIVE_WRITE=1: then MicrosoftLiveWatchIT also watches the site
# around a file it makes and deletes. Removes the stack, its volumes and its
# directory at the end. With --scale it runs MicrosoftLiveScaleIT instead,
# which uploads SCALE_FILES numbered files (default 2000) to the site's
# library, left there, and times passes over them. With --sweep it runs
# MicrosoftLiveSweepIT instead, on a stack with a second sink that it freezes:
# that test kills the core and then the connector inside the document library
# of a full pass and lets it go on.
#   CORE_IMAGE=... SINKS_IMAGE=... CONNECTOR_IMAGE=... scripts/live-stack.sh [--scale | --sweep]
# INTEGRATION_DIR is the core checkout (default ../grpc-integration). Needs
# the MICROSOFT_ credentials and MICROSOFT_SITE_ID in the environment.
set -euo pipefail
task=liveStackTest
if [[ "${1:-}" == --scale ]]; then
  task=liveStackScaleTest
elif [[ "${1:-}" == --sweep ]]; then
  task=liveStackSweepTest
  export COMPOSE_PROFILES=stuck-sink
fi
: "${CORE_IMAGE:?CORE_IMAGE is not set}" "${SINKS_IMAGE:?SINKS_IMAGE is not set}"
: "${CONNECTOR_IMAGE:?CONNECTOR_IMAGE is not set}" "${MICROSOFT_SITE_ID:?MICROSOFT_SITE_ID is not set}"
root=$(cd "$(dirname "$0")/.." && pwd)
core=$(cd "${INTEGRATION_DIR:-$root/../grpc-integration}" && pwd)
cd "$root"
stack=$(mktemp -d)
export CORE_IMAGE SINKS_IMAGE CONNECTOR_IMAGE
# The stack a plain docker compose call is about, those of the tests included.
export COMPOSE_PROJECT_NAME="microsoft-live-stack-$$"
export COMPOSE_ENV_FILES="$stack/stack.env"
export COMPOSE_FILE="$core/compose/compose.yml:$root/compose/connector.yml"
export OKF_RULES_DIR="$root/grpc-microsoft-output/build/okf"
compose() {
  docker compose "$@"
}
cleanup() {
  result=$?
  trap - EXIT
  if [[ -e "$stack/stack.env" ]]; then
    # A failed test can leave the second sink frozen; it cannot stop then.
    compose unpause > /dev/null 2>&1 || true
    if (( result != 0 )); then compose logs --no-color --tail 100 >&2 || true; fi
    compose down --volumes --timeout 10 || result=1
  fi
  # The keys and the bundles belong to the user of the images.
  docker run --rm --network none --user 0:0 -v "$stack:/stack" --entrypoint find "$CORE_IMAGE" \
    /stack -mindepth 1 -delete || result=1
  rmdir "$stack" || result=1
  exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

./gradlew --no-daemon -PintegrationDir="$core" :grpc-microsoft-output:okfPlugin
"$core/compose/new-stack.sh" "$stack"
compose up --detach --wait --wait-timeout 180
STACK_DIR="$stack" OPERATOR_TOKEN=$(sed -n 's/^OPERATOR_TOKEN=//p' "$stack/stack.env") \
  ./gradlew --no-daemon -PintegrationDir="$core" :grpc-microsoft-service:"$task"
