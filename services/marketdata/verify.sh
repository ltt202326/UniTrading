#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
go test ./...
go vet ./...
go run ./cmd/vectors > "$tmp/vectors"
kotlinc ../../broker-api/src/commonMain/kotlin/com/unitrading/marketdata/MarketFrameDecoder.kt VerifyVectors.kt -jvm-target 17 -include-runtime -d "$tmp/verify.jar"
java -jar "$tmp/verify.jar" < "$tmp/vectors"
