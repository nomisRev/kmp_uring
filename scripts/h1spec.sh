#!/usr/bin/env bash
# HTTP/1.1 conformance (h1spec, github.com/uNetworking/h1spec) of the uring servers. h1spec expects its valid requests to
# be answered at /, and its bodies echoed there: it is pointed at /plaintext and /echo instead. Run after
# :uring-app:jvmFatJar and :uring-app:linkReleaseExecutableLinuxArm64 (LinuxX64 on x86-64). Each server runs in its own
# container, h1spec in that container's network. H1SPEC chooses the servers.
set -uo pipefail
cd "$(dirname "$0")/.."
. scripts/servers.sh
COMMIT=f0a5650a20c575fbea0f7179a3a9cfa50f20ba6e
spec=$(mktemp -d)
trap 'rm -rf "$spec"' EXIT
curl -fsSL "https://raw.githubusercontent.com/uNetworking/h1spec/$COMMIT/http_test.ts" |
  sed 's#"GET / HTTP/1.1#"GET /plaintext HTTP/1.1#; s#"POST / HTTP/1.1#"POST /echo HTTP/1.1#' > "$spec/http_test.ts"
status=0
for name in ${H1SPEC:-uring-native uring-jvm}; do
  server=$(docker run -d --rm --security-opt seccomp=unconfined -v "$PWD:/app:ro" uring-bench $(server_cmd "$name"))
  for _ in $(seq 50); do
    docker exec "$server" curl -s -o /dev/null http://localhost:8080/plaintext && break
    sleep 0.2
  done
  echo "[$name]"
  docker run --rm --network "container:$server" -v "$spec:/spec:ro" denoland/deno:2.9.10 \
    run --allow-net /spec/http_test.ts 127.0.0.1 8080 2>&1 | sort || status=1
  docker rm -f "$server" > /dev/null
done
exit $status
