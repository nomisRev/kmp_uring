#!/usr/bin/env bash
# The app fat jar includes the uring JAR and its runtime dependencies. Every suite runs on both JDKs at once, each in
# its own container, and their output follows when all have ended. The JRE images bring the OpenSSL that TLS loads:
# 3.0 with 22, 3.5 with 25.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew -PkotlinVersion=2.5.0 :uring:linuxChecksJar :uring-http:linuxChecksJar :uring-app:jvmFatJar
jar --validate --file uring/build/libs/uring-jvm.jar
logs=$(mktemp -d)
pids=()
for jdk in 22 25; do
  for checks in uring:uring.LinuxChecksKt uring:uring.TlsChecksKt uring-http:uring.http.HttpChecksKt \
      uring-http:uring.http.Http2ChecksKt uring-http:uring.http.HttpsChecksKt; do
    # Few file descriptors, so that LinuxChecks can run out of them.
    docker run --rm --network none --ulimit nofile=400:400 --security-opt seccomp=unconfined \
      -v "$PWD/${checks%%:*}/build/libs:/checks:ro" -v "$PWD/uring-app/build/libs:/app:ro" \
      "eclipse-temurin:$jdk-jre" timeout 45 java --enable-native-access=ALL-UNNAMED \
      -cp "/checks/${checks%%:*}-linux-checks.jar:/app/uring-app-all.jar" "${checks#*:}" \
      > "$logs/${checks#*:} on $jdk" 2>&1 &
    pids+=($!)
  done
done
status=0
for pid in "${pids[@]}"; do wait "$pid" || status=1; done
for log in "$logs"/*; do
  echo "== ${log##*/}"
  cat "$log"
done
rm -rf "$logs"
exit $status
