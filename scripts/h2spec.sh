#!/usr/bin/env bash
# HTTP/2 conformance (h2spec) of the uring servers, on the path that answers with a body: in cleartext with prior
# knowledge on 8080, and over TLS with ALPN on 8443, with a certificate made for the run. Run after :uring-app:jvmFatJar
# and :uring-app:linkReleaseExecutableLinuxArm64 (LinuxX64 on x86-64). Each server runs in its own container, h2spec in
# that container's network. H2SPEC chooses the servers; further arguments go to h2spec, -v say.
#
# Every test must pass but one in cleartext, http2/3.5/2: the port takes HTTP/1.1 too, so bytes that do not start as
# the preface are an HTTP/1.1 request, and h2spec's invalid preface is answered with 400 (RFC 9112, 3), which h2spec
# then reads as a frame. The script fails when any other test fails, or that one passes.
set -uo pipefail
cd "$(dirname "$0")/.."
. scripts/servers.sh
log=$(mktemp)
trap 'rm -f "$log"' EXIT

# The IDs of the tests that h2spec lists as failed after its run, such as http2/3.5/2, one to a line.
failed() {
  awk '
    /^Failures:/ { listed = 1; next }
    !listed { next }
    /^Generic tests/ { group = "generic" }
    /^Hypertext Transfer Protocol/ { group = "http2" }
    /^HPACK/ { group = "hpack" }
    /^ *[0-9]+(\.[0-9]+)*\. / { section = $1; sub(/\.$/, "", section) }
    /^ *× [0-9]+:/ { test = $2; sub(/:$/, "", test); print group "/" section "/" test }
  ' "$1"
}

# Runs h2spec against the server with the arguments after the first three, and compares the tests that fail with
# [expected], separated by spaces.
run() {
  local name=$1 what=$2 expected=$3 got
  shift 3
  echo "[$name] $what"
  docker run --rm --network "container:$server" summerwind/h2spec:2.6.0 -h 127.0.0.1 "$@" | tee "$log"
  got=$(failed "$log" | tr '\n' ' ' | sed 's/ $//')
  if ! grep -q '^[0-9]* tests, ' "$log"; then
    echo "[$name] $what: h2spec did not finish"
    return 1
  elif [ "$got" != "$expected" ]; then
    echo "[$name] $what: failed '${got:-none}', not '${expected:-none}'"
    return 1
  fi
  echo "[$name] $what: ${expected:-no test} failed, as expected"
}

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
  run "$name" cleartext http2/3.5/2 -p 8080 -P /plaintext "$@" || status=1
  run "$name" TLS "" -p 8443 -t -k -P /plaintext "$@" || status=1
  docker rm -f "$server" > /dev/null
done
exit $status
