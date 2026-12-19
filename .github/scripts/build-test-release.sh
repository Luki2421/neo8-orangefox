#!/usr/bin/env bash
# Use the actual release variant with a disposable identity for this build only.
set -euo pipefail
cd "$(dirname "$0")/../.."
work=$(mktemp -d "${RUNNER_TEMP:-/tmp}/franken-test.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
export FRANKEN_KEYSTORE="$work/test.p12"
export FRANKEN_KEY_ALIAS=franken-test
FRANKEN_STORE_PASSWORD=$(openssl rand -hex 32)
export FRANKEN_STORE_PASSWORD
export FRANKEN_KEY_PASSWORD="$FRANKEN_STORE_PASSWORD"
if [[ "${GITHUB_ACTIONS:-}" == true ]]; then
  echo "::add-mask::$FRANKEN_STORE_PASSWORD"
fi

keytool -genkeypair -noprompt -storetype PKCS12 -keystore "$FRANKEN_KEYSTORE" \
  -alias "$FRANKEN_KEY_ALIAS" -keyalg RSA -keysize 3072 -validity 3650 \
  -dname "CN=Franken Flasher Test, O=Test Builds" \
  -storepass:env FRANKEN_STORE_PASSWORD -keypass:env FRANKEN_KEY_PASSWORD

build_release() {
  ./gradlew --no-daemon --no-configuration-cache :app:assembleRelease :app:lintRelease --stacktrace
}
if ! build_release 2>&1 | tee "$work/gradle.log"; then
  grep -Eiq 'HTTP (429|50[0234])|status code (429|50[0234])|timed out|connection reset|temporary failure in name resolution' "$work/gradle.log" || exit 1
  sleep 45
  build_release
fi

# Only the public certificate fingerprint is needed after Gradle finishes.
mkdir -p build
keytool -exportcert -keystore "$FRANKEN_KEYSTORE" -alias "$FRANKEN_KEY_ALIAS" \
  -storepass:env FRANKEN_STORE_PASSWORD | sha256sum | cut -d' ' -f1 > build/test-signer.sha256
