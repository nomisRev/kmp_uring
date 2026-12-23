#!/usr/bin/env bash
# Attacks on a server (uring-http's Attacks.kt): connections that send little, slowly or nothing, floods of frames that
# are not read, rapid reset, MadeYouReset, CONTINUATION, empty frames, an HPACK bomb and TLS handshakes left half
# done. Each must leave the server answering others within a second, its memory within the attack's bound and its file
# descriptors as they were; the server must not write an exception or exit.
#
#   scripts/attack.sh                               # uring-native and uring-jvm, every attack
#   ATTACK=uring-jvm scripts/attack.sh slowloris 'rapid reset'
#   ATTACK=uring-jvm JVM_OPTS=-During.checkMemory=true scripts/attack.sh
#   ATTACK_ROUNDS=5 scripts/attack.sh 'rapid reset'  # each attack five times on the same server
#
# The server runs with THREADS=4 on SERVER_CPUS (default 0-3), the attacks on CLIENT_CPUS (default 4-11), in one
# container of the uring-bench image. The JVM servers get a heap of 1 GiB, touched at start, so that their resident
# memory grows with what is not the heap; JVM_OPTS adds to that. Kotlin/Native's heap starts small and grows once, by up
# to some 200 MiB: a native server's bounds take HEAP_SLACK_MIB more, 192 unless given. A probe may wait for a second, or
# PROBE_MILLIS.
set -uo pipefail
cd "$(dirname "$0")/.."

if [ "${1:-}" = inside ]; then
  name=$2 command=$3 server_cpus=$4 client_cpus=$5
  shift 5
  case $name in *native*) export HEAP_SLACK_MIB=${HEAP_SLACK_MIB:-192} ;; esac
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout /tmp/key.pem -out /tmp/cert.pem -days 2 \
    -subj /CN=localhost -addext subjectAltName=DNS:localhost,IP:127.0.0.1 2>/dev/null
  # exec, so that $! is the server's own process.
  THREADS=4 TLS_CERT=/tmp/cert.pem TLS_KEY=/tmp/key.pem bash -c "exec taskset -c $server_cpus $command" > /tmp/server.log 2>&1 &
  pid=$!
  for _ in $(seq 100); do curl -sk -o /dev/null https://localhost:8443/ && break; sleep 0.2; done
  echo "== $name"
  status=0
  taskset -c "$client_cpus" java -Xmx2g --enable-native-access=ALL-UNNAMED \
    -cp /app/uring-http/build/libs/uring-http-linux-checks.jar:/app/uring-app/build/libs/uring-app-all.jar \
    uring.http.AttacksKt "$pid" "$@" || status=1
  if ! kill -0 "$pid" 2>/dev/null; then echo "FAIL: the server exited"; status=1; fi
  if grep -E 'Exception|^uring memory check|Error' /tmp/server.log > /tmp/problems; then
    echo "FAIL: the server wrote:"; head -20 /tmp/problems | sed 's/^/    /'; status=1
  fi
  kill "$pid" 2>/dev/null
  exit $status
fi

JVM_OPTS="-Xms1g -Xmx1g -XX:+AlwaysPreTouch ${JVM_OPTS:-}"
. scripts/servers.sh
status=0
for name in ${ATTACK:-uring-native uring-jvm}; do
  docker run --rm --security-opt seccomp=unconfined --ulimit nofile=200000:200000 -e ATTACK_ROUNDS -e HEAP_SLACK_MIB -e PROBE_MILLIS \
    --sysctl net.ipv4.ip_local_port_range="10000 65000" -v "$PWD:/app:ro" uring-bench \
    bash /app/scripts/attack.sh inside "$name" "$(server_cmd "$name")" "${SERVER_CPUS:-0-3}" "${CLIENT_CPUS:-4-11}" "$@" \
    || status=1
done
exit $status
