#!/usr/bin/env bash
# HTTP/1.1 parsing of uring-http beside other servers, with the HTTP Garden: the same bytes go to every server, and
# each one's interpretation, which its echo returns, is compared. GARDEN is a clone of
# https://github.com/narfindustries/http-garden, at b417e80 when the script made it. The first run builds the Garden's
# base image and three origins to compare with, go_stdlib, hyper and nginx: about 7 minutes and 15 GB of images. Run
# after :uring-http:linuxChecksJar and :uring-app:jvmFatJar.
#
#   scripts/garden.sh                      payloads of scripts/garden/payloads.txt and the Garden's trophies
#   scripts/garden.sh fuzz -n 1000 --rng-seed 1
#
# The Garden's tools run in a container of its network, with the Docker socket, through which they find the servers.
# Its files are mounted read-only, with ours beside them. uring-http refuses requests with a body, which the Garden's
# quirks cannot say: --refuses-bodies counts that refusal as agreement.
set -euo pipefail
cd "$(dirname "$0")/.."
garden=${GARDEN:?the folder of a clone of http-garden, made when it does not exist}
servers=(go_stdlib hyper nginx)
if [ ! -d "$garden" ]; then
  git clone -q https://github.com/narfindustries/http-garden "$garden"
  git -C "$garden" checkout -q b417e806c1b15e8ea0b9312f81a91fbdcbc7a83e
fi
garden=$(cd "$garden" && pwd)
compose=(docker compose -p http-garden -f "$garden/docker-compose.yml")
docker image inspect http-garden-soil > /dev/null 2>&1 || docker build -q -t http-garden-soil "$garden/images/http-garden-soil"
for name in "${servers[@]}"; do
  docker image inspect "http-garden-$name" > /dev/null 2>&1 || "${compose[@]}" build "$name"
done
docker build -q -t uring-garden-tools - > /dev/null <<'DOCKERFILE'
FROM http-garden-soil
RUN python3 -m venv /venv && /venv/bin/pip install -q docker==7.1.0 pyyaml==6.0.3 tqdm==4.67.3
DOCKERFILE

out=$("${compose[@]}" up -d --no-build "${servers[@]}" 2>&1) || { echo "$out"; exit 1; }
docker rm -f uring_bench > /dev/null 2>&1 || true
docker run -d --rm --name uring_bench --network http-garden_default --label com.docker.compose.service=uring_bench \
  --security-opt seccomp=unconfined -v "$PWD:/app:ro" uring-bench java --enable-native-access=ALL-UNNAMED \
  -cp /app/uring-http/build/libs/uring-http-linux-checks.jar:/app/uring-app/build/libs/uring-app-all.jar \
  uring.http.GardenEchoKt > /dev/null
trap 'docker rm -f uring_bench > /dev/null; "${compose[@]}" rm -sf "${servers[@]}" > /dev/null 2>&1' EXIT
# Every container of the network needs the label, by which the Garden's tools know it.
docker run --rm --network http-garden_default --label com.docker.compose.service=garden_wait http-garden-soil sh -c '
  for server in go_stdlib:443 hyper:80 nginx:80 uring_bench:8080; do
    for _ in $(seq 100); do ncat -z "${server%:*}" "${server#*:}" 2> /dev/null && break; sleep 0.1; done
  done'

[ $# -gt 0 ] || set -- check --file uring/payloads.txt --trophies --only-diffs
command=$1
shift
docker run --rm -i --network http-garden_default --label com.docker.compose.service=garden_tools \
  -v /var/run/docker.sock:/var/run/docker.sock -e PYTHONDONTWRITEBYTECODE=1 \
  -v "$garden/tools:/work/tools:ro" -v "$garden/docker-compose.yml:/work/docker-compose.yml:ro" \
  -v "$garden/quirks.yml:/work/quirks.yml:ro" -v "$garden/TROPHIES.md:/work/TROPHIES.md:ro" \
  -v "$PWD/scripts/garden/external-services.yml:/work/external-services.yml:ro" -v "$PWD/scripts/garden:/work/uring:ro" \
  -w /work uring-garden-tools /venv/bin/python /work/uring/run.py "$command" \
  --servers uring_bench,"$(IFS=,; echo "${servers[*]}")" --focus uring_bench --refuses-bodies uring_bench "$@"
