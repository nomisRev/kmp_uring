#!/usr/bin/env bash
# The app fat jar includes the uring MR JAR and its runtime dependencies.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew -PkotlinVersion=2.5.0 :uring:linuxChecksJar :uring-app:jvmFatJar
jar --validate --file uring/build/libs/uring-jvm.jar
for jdk in 17 25; do
  docker run --rm --network none --security-opt seccomp=unconfined \
    -v "$PWD/uring/build/libs:/checks:ro" -v "$PWD/uring-app/build/libs:/app:ro" \
    "eclipse-temurin:$jdk-jre" timeout 45 java --enable-native-access=ALL-UNNAMED \
    -cp '/checks/uring-linux-checks.jar:/app/uring-app-all.jar' uring.LinuxChecksKt
done
