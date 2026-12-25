#!/usr/bin/env bash
# Edge cases of a server: a head split across two reads, refused heads, Connection: close.
set -uo pipefail
cd "$(dirname "$0")/.."
. scripts/servers.sh
for name in ${EDGE:-uring-native uring-jvm}; do
docker run --rm --security-opt seccomp=unconfined -v "$PWD:/app:ro" uring-bench bash -c "
$(server_cmd $name) >/tmp/server.log 2>&1 &
for i in \$(seq 50); do curl -s -o /dev/null localhost:8080/ && break; sleep 0.2; done
send() { exec 3<>/dev/tcp/127.0.0.1/8080; for part in \"\$@\"; do printf \"\$part\" >&3; sleep 0.2; done; timeout 0.5 cat <&3 | tr -d '\r' | grep -o 'HTTP/1.1 [0-9]*' | tr '\n' ' '; echo; exec 3>&-; }
echo -n 'split head:        '; send 'GET /users/4' '2 HTTP/1.1\r\nHo' 'st: x\r\n\r\n'
echo -n 'split pipelined:   '; send 'GET /plaintext HTTP/1.1\r\n\r\nGET /pla' 'intext HTTP/1.1\r\n\r\n'
echo -n 'bare LF:           '; send 'GET /plaintext HTTP/1.1\nHost: x\n\n'
echo -n 'space in name:     '; send 'GET /plaintext HTTP/1.1\r\nHo st: x\r\n\r\n'
echo -n 'obs-fold:          '; send 'GET /plaintext HTTP/1.1\r\nA: b\r\n c\r\n\r\n'
echo -n 'HTTP/2.0:          '; send 'GET /plaintext HTTP/2.0\r\n\r\n'
echo -n 'with a body:       '; send 'POST /plaintext HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc'
echo -n 'close then more:   '; send 'GET /plaintext HTTP/1.1\r\nConnection: close\r\n\r\nGET /plaintext HTTP/1.1\r\n\r\n'
echo -n 'HTTP/1.0:          '; send 'GET /plaintext HTTP/1.0\r\n\r\nGET /plaintext HTTP/1.0\r\n\r\n'
echo -n 'head too large:    '; send \"GET /\$(printf 'a%.0s' \$(seq 9000)) HTTP/1.1\r\n\r\n\"
echo -n 'still serving:     '; curl -s -o /dev/null -w '%{http_code}\n' localhost:8080/plaintext
echo -n '1000 connections:  '; oha --no-tui --json -n 20000 -c 1000 http://127.0.0.1:8080/users/42 | jq -c '.statusCodeDistribution'
echo -n 'server log:        '; tail -2 /tmp/server.log | tr '\n' ' '; echo
" | sed "s/^/[$name] /"
done
