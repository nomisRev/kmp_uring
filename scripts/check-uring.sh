#!/usr/bin/env bash
# The app fat jar includes the uring JAR and its runtime dependencies.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew -PkotlinVersion=2.5.0 :uring:linuxChecksJar :uring-http:linuxChecksJar :uring-app:jvmFatJar
jar --validate --file uring/build/libs/uring-jvm.jar
for jdk in 22 25; do
  for checks in uring:uring.LinuxChecksKt uring-http:uring.http.HttpChecksKt; do
    docker run --rm --network none --security-opt seccomp=unconfined \
      -v "$PWD/${checks%%:*}/build/libs:/checks:ro" -v "$PWD/uring-app/build/libs:/app:ro" \
      "eclipse-temurin:$jdk-jre" timeout 45 java --enable-native-access=ALL-UNNAMED \
      -cp "/checks/${checks%%:*}-linux-checks.jar:/app/uring-app-all.jar" "${checks#*:}"
  done
done
