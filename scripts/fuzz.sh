#!/usr/bin/env bash
# Coverage-guided fuzzing with Jazzer (github.com/CodeIntelligenceTesting/jazzer) of what reads a client's bytes:
# request heads, chunk and field lines, and HPACK blocks against the JDK's decoder, parsed directly with each read of
# native memory checked against the input; and HTTP/1.1 and HTTP/2 connections to a server on loopback, which must not
# fail, hang, or send what the client did not allow, and whose memory is checked (-During.checkMemory=true). The targets are in uring-http/src/jvmTest/kotlin/uring/http/fuzz.
# They run at once in one container for FUZZ_TIME seconds, 300 by default; FUZZ chooses them. Corpora
# stay in build/fuzz/corpus for the next run, and an input that fails is kept in build/fuzz/findings with a Java
# reproducer. Run after :uring-http:linuxChecksJar, :uring-http:fuzzHooksJar and :uring-app:jvmFatJar.
set -uo pipefail
cd "$(dirname "$0")/.."
VERSION=0.30.0
case "$(uname -m)" in
  x86_64) asset=jazzer-linux-x86-64.tar.gz sum=6eeaf0026d75599b07527d93b576593ce847cfca8b337a579971a5a9cdf792d0 ;;
  *) asset=jazzer-linux-arm64.tar.gz sum=16636a4d3e98f1d3a7fcf59d4ab37f5be1d1ad6df9d94d5c3ca8de644838e369 ;;
esac
dir=build/fuzz
jazzer=$dir/jazzer-$VERSION
if [ ! -f "$jazzer/jazzer_standalone.jar" ]; then
  mkdir -p "$jazzer"
  curl -fsSL -o "$dir/$asset" "https://github.com/CodeIntelligenceTesting/jazzer/releases/download/v$VERSION/$asset" || exit 1
  echo "$sum  $dir/$asset" | shasum -a 256 -c - > /dev/null || { echo "$asset: not the published file" >&2; exit 1; }
  tar xzf "$dir/$asset" -C "$jazzer" jazzer_standalone.jar
  rm "$dir/$asset"
fi
mkdir -p "$dir/findings"
targets=${FUZZ:-HeadFuzz LineFuzz HpackFuzz Http1Fuzz Http2Fuzz}
time=${FUZZ_TIME:-300}
for target in $targets; do
  mkdir -p "$dir/corpus/$target"
  rm -f "$dir/$target.log" "$dir/$target.status"
done
# One container for all the targets, whose output goes to files in the mount and not through Docker's streams. A
# target that has not ended a few minutes past its time is killed; an input may take at most 30 seconds. Exceptions
# keep their stack traces however often they are thrown: HpackFuzz tells the JDK's own failures by theirs.
docker run --rm --network none --security-opt seccomp=unconfined -e "TARGETS=$targets" -e "TIME=$time" \
  -e "VERSION=$VERSION" -v "$PWD/$dir:/fuzz" -v "$PWD/uring-http/build/libs:/checks:ro" \
  -v "$PWD/uring-app/build/libs:/app:ro" eclipse-temurin:25-jdk bash -c '
    for target in $TARGETS; do
      case $target in Http1Fuzz|Http2Fuzz) checked=-During.checkMemory=true ;; *) checked= ;; esac
      {
        timeout -s KILL $((TIME + 180)) java $checked -Xmx1g -XX:-OmitStackTraceInFastThrow -XX:+EnableDynamicAgentLoading --enable-native-access=ALL-UNNAMED \
          --add-opens java.net.http/jdk.internal.net.http.hpack=ALL-UNNAMED \
          -cp "/fuzz/jazzer-$VERSION/jazzer_standalone.jar:/checks/uring-http-fuzz-hooks.jar:/checks/uring-http-linux-checks.jar:/app/uring-app-all.jar" \
          com.code_intelligence.jazzer.Jazzer --target_class="uring.http.fuzz.$target" \
          --instrumentation_includes="uring.**" --custom_hook_includes="uring.**" \
          --custom_hooks=uring.http.fuzz.MemoryHooks --reproducer_path=/fuzz/findings \
          -artifact_prefix="/fuzz/findings/$target-" -max_total_time="$TIME" -timeout=30 -print_final_stats=1 \
          "/fuzz/corpus/$target" > "/fuzz/$target.log" 2>&1
        echo $? > "/fuzz/$target.status"
      } &
    done
    wait'
status=0
for target in $targets; do
  if [ "$(cat "$dir/$target.status" 2>/dev/null)" = 0 ]; then
    echo "$target: $(grep -o 'stat::number_of_executed_units: [0-9]*' "$dir/$target.log" | grep -o '[0-9]*$') inputs," \
      "$(ls "$dir/corpus/$target" | wc -l | tr -d ' ') in the corpus, $(grep -o 'cov: [0-9]*' "$dir/$target.log" | tail -1)"
  else
    status=1
    echo "$target failed (exit $(cat "$dir/$target.status" 2>/dev/null || echo none)), see $dir/$target.log:"
    grep -A 30 -m 1 "== Java Exception\|ERROR: libFuzzer\|Exception in thread\|ALARM: working on the last Unit\|^uring memory check" \
      "$dir/$target.log" || tail -20 "$dir/$target.log"
  fi
done
exit $status
