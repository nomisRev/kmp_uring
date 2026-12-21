#!/usr/bin/env bash
# Puts the SuspendApp example through its scenarios on Native, Java 22 and Java 25. Arguments: a regex for their names.
set -uo pipefail
cd "$(dirname "$0")/.."
./gradlew -q :uring-example:jvmFatJar :uring-example:linkReleaseExecutableLinuxArm64 :uring-example:linkScenariosReleaseExecutableLinuxArm64 || exit 1
docker build -q -t uring-example-check scripts/example >/dev/null || exit 1
logs=$(mktemp -d); pids=()
run() { docker run --rm --network none "$@"; }
mounts=(-v "$PWD/uring-example:/app:ro" -v "$PWD/scripts/example:/s:ro")
for target in native java22 java25; do
  run --cpus 5 --cap-add SYS_PTRACE --security-opt seccomp=unconfined "${mounts[@]}" uring-example-check \
    timeout 200 python3 /s/scenarios.py $target "${1:-}" >"$logs/$target" 2>&1 & pids+=($!)
done
native=/app/build/bin/linuxArm64/releaseExecutable/uring-example.kexe
jvm="java --enable-native-access=ALL-UNNAMED -jar /app/build/libs/uring-example-all.jar"
# As PID 1 of a container, stopped by docker, and in one that forbids io_uring, as Docker does by default.
container() {
  local id code begin took
  id=$(docker run -d --network none --security-opt seccomp=unconfined "${mounts[@]}" uring-example-check $2)
  for _ in $(seq 50); do docker logs "$id" 2>&1 | grep -q listening && break; sleep 0.1; done
  begin=$SECONDS; docker stop "$id" >/dev/null; took=$((SECONDS - begin))
  code=$(docker inspect -f '{{.State.ExitCode}}' "$id")
  [ "$code" = 143 ] && [ $took -lt 5 ] && docker logs "$id" 2>&1 | grep -q "database closed" && r="ok  " || r=FAIL
  echo "$r $1 PID 1 and docker stop: exit $code"; docker rm "$id" >/dev/null
  out=$(run "${mounts[@]}" uring-example-check timeout 20 $2 2>&1); code=$?
  [ $code = 255 ] && grep -q "io_uring_setup failed" <<<"$out" && grep -q "database closed" <<<"$out" && r="ok  " || r=FAIL
  echo "$r $1 io_uring forbidden: exit $code, $(grep -o 'io_uring_setup failed.*' <<<"$out" | head -1)"
}
container native "$native" >"$logs/container-native" 2>&1 & pids+=($!)
container java25 "$jvm" >"$logs/container-jvm" 2>&1 & pids+=($!)
for pid in "${pids[@]}"; do wait "$pid"; done
cat "$logs"/*; ! grep -q "^FAIL" "$logs"/* && [ "$(grep -h "passed$" "$logs"/* | wc -l)" -eq 3 ]; status=$?
rm -r "$logs"; exit $status
