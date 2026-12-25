#!/usr/bin/env bash
# The app fat jar includes the uring JAR and its runtime dependencies. Every suite runs on both JDKs at once, each in
# its own container, and their output follows when all have ended. The JRE images bring the OpenSSL that TLS loads:
# 3.0 with 22, 3.5 with 25. On 25 every suite runs a second time with checked memory (-During.checkMemory=true, see
# MemoryCheck): each access to native memory, and each range handed to the kernel or OpenSSL, must lie in memory the
# code has. Last, a probe makes each misuse that checked memory must catch. Before them, scripts/method-sizes.sh checks
# that HotSpot compiles the app's request loop. With LONG=1 LongChecks runs too, on each JDK and with checked memory:
# minutes, not seconds.
set -euo pipefail
cd "$(dirname "$0")/.."
./gradlew -PkotlinVersion=2.5.0 :uring:linuxChecksJar :uring-http:linuxChecksJar :uring-app:jvmFatJar
jar --validate --file uring/build/libs/uring-jvm.jar
scripts/method-sizes.sh
logs=$(mktemp -d)
pids=()

# Runs [main] of [module]'s checks on [jdk] with the JVM options [opts], and the arguments that follow, for at most
# [limit] seconds.
limit=90
run() {
  local module=$1 main=$2 jdk=$3 opts=$4
  shift 4
  # Few file descriptors, so that LinuxChecks can run out of them.
  docker run --rm --network none --ulimit nofile=400:400 --security-opt seccomp=unconfined \
    -v "$PWD/$module/build/libs:/checks:ro" -v "$PWD/uring-app/build/libs:/app:ro" \
    "eclipse-temurin:$jdk-jre" timeout $limit java $opts --enable-native-access=ALL-UNNAMED \
    -cp "/checks/$module-linux-checks.jar:/app/uring-app-all.jar" "$main" "$@"
}

suites="uring:uring.LinuxChecksKt uring:uring.TlsChecksKt uring-http:uring.http.HttpChecksKt
    uring-http:uring.http.Http2ChecksKt uring-http:uring.http.HttpsChecksKt"
[ "${LONG:-}" = 1 ] && suites+=" uring-http:uring.http.LongChecksKt"
for checks in $suites; do
  case $checks in *LongChecks*) limit=600 ;; *) limit=90 ;; esac
  for jdk in 22 25; do
    run "${checks%%:*}" "${checks#*:}" "$jdk" "" > "$logs/${checks#*:} on $jdk" 2>&1 &
    pids+=($!)
  done
  run "${checks%%:*}" "${checks#*:}" 25 -During.checkMemory=true > "$logs/${checks#*:} on 25, memory checked" 2>&1 &
  pids+=($!)
done
limit=90
status=0
for pid in "${pids[@]}"; do wait "$pid" || status=1; done
for log in "$logs"/*; do
  echo "== ${log##*/}"
  cat "$log"
done
rm -rf "$logs"

# Each misuse halts the probe with 66 and what checked memory found.
for misuse in use-after-free past-the-end wrong-free chunk-after-release past-the-chunk write-during-send; do
  code=0
  out=$(run uring uring.MemoryCheckProbeKt 25 -During.checkMemory=true "$misuse" 2>&1) || code=$?
  if [ "$code" = 66 ] && grep -q "^uring memory check: " <<< "$out"; then
    echo "== checked memory caught $misuse: $(grep -m1 "^uring memory check: " <<< "$out" | cut -c21-)"
  else
    echo "== checked memory missed $misuse (exit $code):"
    echo "$out"
    status=1
  fi
done
exit $status
