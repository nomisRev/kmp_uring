#!/usr/bin/env bash
# Edge cases of a server: a head split across two reads, refused heads, Connection: close, HTTP/2, and HTTPS on 8443
# with a certificate made for the run (TLS_CERT and TLS_KEY), for a server that takes them.
set -uo pipefail
cd "$(dirname "$0")/.."
. scripts/servers.sh
for name in ${EDGE:-uring-native uring-jvm}; do
docker run --rm --security-opt seccomp=unconfined -v "$PWD:/app:ro" uring-bench bash -c "
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout /tmp/key.pem -out /tmp/cert.pem -days 2 \
  -subj /CN=localhost -addext subjectAltName=DNS:localhost,IP:127.0.0.1 2>/dev/null
TLS_CERT=/tmp/cert.pem TLS_KEY=/tmp/key.pem $(server_cmd $name) >/tmp/server.log 2>&1 &
for i in \$(seq 50); do curl -s -o /dev/null localhost:8080/ && break; sleep 0.2; done
send() { exec 3<>/dev/tcp/127.0.0.1/8080; for part in \"\$@\"; do printf \"\$part\" >&3; sleep 0.2; done; timeout 0.5 cat <&3 | tr -d '\r' | grep -o 'HTTP/1.1 [0-9]*' | tr '\n' ' '; echo; exec 3>&-; }
echo -n 'split head:        '; send 'GET /users/4' '2 HTTP/1.1\r\nHo' 'st: x\r\n\r\n'
echo -n 'split pipelined:   '; send 'GET /plaintext HTTP/1.1\r\nHost: x\r\n\r\nGET /pla' 'intext HTTP/1.1\r\nHost: x\r\n\r\n'
echo -n 'bare LF:           '; send 'GET /plaintext HTTP/1.1\nHost: x\n\n'
echo -n 'space in name:     '; send 'GET /plaintext HTTP/1.1\r\nHo st: x\r\n\r\n'
echo -n 'obs-fold:          '; send 'GET /plaintext HTTP/1.1\r\nHost: x\r\nA: b\r\n c\r\n\r\n'
echo -n 'HTTP/2.0:          '; send 'GET /plaintext HTTP/2.0\r\n\r\n'
echo -n 'with a body:       '; send 'POST /plaintext HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc'
echo -n 'close then more:   '; send 'GET /plaintext HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\nGET /plaintext HTTP/1.1\r\nHost: x\r\n\r\n'
echo -n 'HTTP/1.0:          '; send 'GET /plaintext HTTP/1.0\r\n\r\nGET /plaintext HTTP/1.0\r\n\r\n'
echo -n 'no Host:           '; send 'GET /plaintext HTTP/1.1\r\n\r\n'
echo -n 'two Host:          '; send 'GET /plaintext HTTP/1.1\r\nHost: x\r\nHost: y\r\n\r\n'
echo -n 'HTTP/1.2:          '; send 'GET /plaintext HTTP/1.2\r\nHost: x\r\n\r\n'
echo -n 'empty lines first: '; send '\r\n\r\nGET /plaintext HTTP/1.1\r\nHost: x\r\n\r\n\r\nGET /plaintext HTTP/1.1\r\nHost: x\r\n\r\n'
echo -n 'head too large:    '; send \"GET /\$(printf 'a%.0s' \$(seq 9000)) HTTP/1.1\r\n\r\n\"
echo -n 'still serving:     '; curl -s -o /dev/null -w '%{http_code}\n' localhost:8080/plaintext
echo -n '1000 connections:  '; oha --no-tui --json -n 20000 -c 1000 http://127.0.0.1:8080/users/42 | jq -c '.statusCodeDistribution'
echo -n 'HTTP/2:            '; curl -s --http2-prior-knowledge -w ' %{http_version} %{http_code}\n' localhost:8080/plaintext
echo -n 'HTTP/2 HEAD:       '; curl -s --http2-prior-knowledge -I localhost:8080/plaintext | tr -d '\r' | tr '\n' ' '; echo
echo -n '10 x 100 streams:  '; oha --no-tui --json --http2 -n 20000 -c 10 -p 100 http://127.0.0.1:8080/users/42 | jq -c '.statusCodeDistribution'
tls() { timeout 5 openssl s_client -connect 127.0.0.1:8443 \"\$@\" 2>&1; }
echo -n 'HTTPS HTTP/2:      '; curl -sk --http2 -w ' %{http_version} %{http_code}\n' https://localhost:8443/plaintext
echo -n 'HTTPS HTTP/1.1:    '; curl -sk --http1.1 -w ' %{http_version} %{http_code}\n' https://localhost:8443/plaintext
echo -n 'TLS 1.3, ALPN:     '; sleep 0.2 | tls -alpn h2,http/1.1 -sess_out /tmp/session | grep -E '^(New|ALPN)' | tr '\n' ' '; echo
echo -n 'resumed:           '; sleep 0.2 | tls -sess_in /tmp/session | grep -E '^(New|Reused)'
echo -n 'TLS 1.2:           '; sleep 0.2 | tls -tls1_2 | grep -E '^New'
# Security level 0 lets the client offer what the server is to refuse.
echo -n 'TLS 1.1:           '; sleep 0.2 | tls -tls1_1 -cipher DEFAULT:@SECLEVEL=0 | grep -oE 'alert protocol version|^New.*' | head -1
echo -n 'CBC on TLS 1.2:    '; sleep 0.2 | tls -tls1_2 -cipher ECDHE-ECDSA-AES128-SHA | grep -oE 'alert handshake failure|^New.*' | head -1
echo -n 'ffdhe8192:         '; sleep 0.2 | tls -tls1_3 -groups ffdhe8192 | grep -oE 'alert handshake failure|^New, TLS.*' | head -1
echo -n 'renegotiation:     '; (sleep 0.3; echo R; sleep 0.3) | tls -tls1_2 | grep -oE 'RENEGOTIATING|no renegotiation' | tr '\n' ' '; echo
echo -n 'HTTP to 8443:      '; curl -s -o /dev/null -w '%{http_code}' http://localhost:8443/plaintext; echo \" exit \$?\"
echo -n 'HTTPS 1000 conns:  '; oha --no-tui --json --insecure -n 20000 -c 1000 https://127.0.0.1:8443/users/42 | jq -c '.statusCodeDistribution'
echo -n 'HTTPS 10 x 100:    '; oha --no-tui --json --insecure --http2 -n 20000 -c 10 -p 100 https://127.0.0.1:8443/users/42 | jq -c '.statusCodeDistribution'
echo -n 'server log:        '; tr '\n' ' ' < /tmp/server.log | cut -c1-400; echo
" | sed "s/^/[$name] /"
done
