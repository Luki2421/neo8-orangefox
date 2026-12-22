#!/usr/bin/env bash
# Wariant release, podpisany stalym kluczem app/franken.p12 (albo kluczem ze zmiennych FRANKEN_*).
# Jedno ponowienie tylko przy bledach sieci (np. HTTP 429 z Maven Central).
set -euo pipefail
cd "$(dirname "$0")/../.."
log=$(mktemp "${RUNNER_TEMP:-/tmp}/franken-gradle.XXXXXXXX")
trap 'rm -f -- "$log"' EXIT

build_release() {
  ./gradlew --no-daemon --no-configuration-cache :app:assembleRelease :app:lintRelease --stacktrace
}
if ! build_release 2>&1 | tee "$log"; then
  grep -Eiq 'HTTP (429|50[0234])|status code (429|50[0234])|timed out|connection reset|temporary failure in name resolution' "$log" || exit 1
  sleep 45
  build_release
fi
