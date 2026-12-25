#!/usr/bin/env bash
# Run after :uring-app:jvmFatJar. Pass a saved app fat JAR to compare revisions.
set -euo pipefail
app=${1:-"$(dirname "$0")/../uring-app/build/libs/uring-app-all.jar"}
app="$(cd "$(dirname "$app")" && pwd)/$(basename "$app")"
cd "$(dirname "$0")/.."
docker run --rm --network none --security-opt seccomp=unconfined -e THREADS=1 \
  -v "$app:/app.jar:ro" -v "$PWD/bench/UringAllocations.java:/UringAllocations.java:ro" \
  uring-bench java -Xmx256m --enable-native-access=ALL-UNNAMED -cp /app.jar /UringAllocations.java
