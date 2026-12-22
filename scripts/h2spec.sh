#!/usr/bin/env bash
# HTTP/2 conformance (h2spec) of the uring servers, on the path that answers with a body: in cleartext with prior
# knowledge on 8080, and over TLS with ALPN on 8443, with a certificate made for the run. Run after :uring-app:jvmFatJar
# and :uring-app:linkReleaseExecutableLinuxArm64 (LinuxX64 on x86-64). Each server runs in its own container, h2spec in
# that container's network. H2SPEC chooses the servers; further arguments go to h2spec, -v say.
set -uo pipefail
cd "$(dirname "$0")/.."
. scripts/servers.sh
status=0
for name in ${H2SPEC:-uring-native uring-jvm}; do
  server=$(docker run -d --rm --security-opt seccomp=unconfined -v "$PWD:/app:ro" uring-bench bash -c "
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout /tmp/key.pem -out /tmp/cert.pem \
      -days 2 -subj /CN=localhost -addext subjectAltName=DNS:localhost,IP:127.0.0.1 2>/dev/null
    TLS_CERT=/tmp/cert.pem TLS_KEY=/tmp/key.pem exec $(server_cmd "$name")")
  for _ in $(seq 50); do
    docker exec "$server" curl -sk -o /dev/null https://localhost:8443/plaintext && break
    sleep 0.2
  done
  echo "[$name] cleartext"
  docker run --rm --network "container:$server" summerwind/h2spec:2.6.0 -h 127.0.0.1 -p 8080 -P /plaintext "$@" || status=1
  echo "[$name] TLS"
  docker run --rm --network "container:$server" summerwind/h2spec:2.6.0 -h 127.0.0.1 -p 8443 -t -k -P /plaintext "$@" || status=1
  docker rm -f "$server" > /dev/null
done
exit $status
