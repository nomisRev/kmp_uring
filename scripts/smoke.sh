#!/usr/bin/env bash
# Start each server in the image and check that its answers are the same bytes.
set -uo pipefail
cd "$(dirname "$0")/.."
ROOT=$PWD
. scripts/servers.sh
for name in ${SMOKE:-$SERVERS}; do
  docker run --rm --security-opt seccomp=unconfined -v "$ROOT:/app:ro" uring-bench bash -c "
    $(server_cmd $name) >/tmp/server.log 2>&1 &
    for i in \$(seq 50); do curl -s -o /dev/null localhost:8080/ && break; sleep 0.2; done
    for p in /plaintext /users/42 /users/99 /users/x /nope /plaintext?x=1 ${EXTRA:-}; do
      printf '%s ' \$p; curl -s -i \"localhost:8080\$p\" | tr -d '\r' | tr '\n' '|'; echo
    done
    printf 'GET /plaintext HTTP/1.1\r\nHost: x\r\n\r\nGET /users/42 HTTP/1.1\r\nHost: x\r\n\r\n' | timeout 1 bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080; cat >&3; timeout 0.5 cat <&3' | grep -o 'HTTP/1.1 [0-9]*' | wc -l | sed 's/^/pipelined responses: /'
    head -3 /tmp/server.log" | sed "s/^/[$name] /"
done
