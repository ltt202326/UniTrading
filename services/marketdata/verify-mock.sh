#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
tmp=$(mktemp -d)
cleanup() {
    if [[ -n "${pid:-}" ]]; then
        kill "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
    fi
    rm -rf "$tmp"
}
trap cleanup EXIT
port=${MD_TEST_PORT:-18443}
go build -o "$tmp/mockfeed" ./cmd/mockfeed
kotlinc ../../broker-api/src/commonMain/kotlin/com/unitrading/marketdata/MarketFrameDecoder.kt VerifyMockFeed.kt \
    -jvm-target 17 -include-runtime -d "$tmp/probe.jar"

# Use an isolated trust store for this process only.
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=localhost' -addext 'subjectAltName=IP:127.0.0.1' \
    -keyout "$tmp/key" -out "$tmp/cert" 2>"$tmp/openssl.log" || { cat "$tmp/openssl.log" >&2; exit 1; }
keytool -importcert -alias mock -file "$tmp/cert" -keystore "$tmp/test.p12" -storepass changeit -noprompt
MD_MOCK_RIM_TOKEN=$(openssl rand -hex 32)
export MD_MOCK_RIM_TOKEN MD_MOCK_TDV_TOKEN="$MD_MOCK_RIM_TOKEN"
"$tmp/mockfeed" -cert "$tmp/cert" -key "$tmp/key" -listen "127.0.0.1:$port" &
pid=$!
java -Djavax.net.ssl.trustStore="$tmp/test.p12" -Djavax.net.ssl.trustStorePassword=changeit -jar "$tmp/probe.jar" "$port"
