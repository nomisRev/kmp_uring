#!/usr/bin/env bash
# HotSpot compiles no method of more than 8,000 bytes of bytecode: a larger one runs interpreted for ever. serveHttp
# inlines its loop and the handler into the caller, so the loop alone must stay small, and the app's routes with it
# under the limit. The parser's byte classes are tested per byte, and its tests of eight bytes per word: each must stay
# small enough to inline anywhere.
# Takes the jars that scripts/check-uring.sh builds.
set -euo pipefail
cd "$(dirname "$0")/.."
echo "== serveHttp's loop, inlined with a handler that only responds:"
java scripts/MethodSizes.java 1000 uring-http/build/libs/uring-http-linux-checks.jar uring/http/InlinedSizeKt
echo "== the app's methods:"
java scripts/MethodSizes.java 8000 uring-app/build/libs/uring-app-all.jar bench/
echo "== the parser's byte classes and word tests:"
java scripts/MethodSizes.java 35 uring-app/build/libs/uring-app-all.jar uring/http/ParserKt.is uring/http/ParserKt.controls \
  uring/http/ParserKt.targetStops uring/http/ParserKt.hostWord
