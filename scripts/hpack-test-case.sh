#!/usr/bin/env bash
# The HPACK decoder on the stories of hpack-test-case (github.com/http2jp/hpack-test-case): blocks that eleven other
# implementations encoded, which must decode to the fields their story says. Run after :uring-http:linuxChecksJar and
# :uring-app:jvmFatJar.
set -euo pipefail
cd "$(dirname "$0")/.."
COMMIT=8a1406e7d14bfcb6c046021f13cc15cfb162726d
cases=$(mktemp -d)
trap 'rm -rf "$cases"' EXIT
git -C "$cases" init -q
git -C "$cases" fetch -q --depth 1 https://github.com/http2jp/hpack-test-case.git "$COMMIT"
git -C "$cases" checkout -q FETCH_HEAD
docker run --rm --network none --security-opt seccomp=unconfined -v "$cases:/cases:ro" \
  -v "$PWD/uring-http/build/libs:/checks:ro" -v "$PWD/uring-app/build/libs:/app:ro" eclipse-temurin:25-jre \
  java --enable-native-access=ALL-UNNAMED -cp /checks/uring-http-linux-checks.jar:/app/uring-app-all.jar \
  uring.http.HpackCasesKt /cases
