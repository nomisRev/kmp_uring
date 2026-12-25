#!/usr/bin/env bash
# Clone Kronos at the commit the benchmarks were run against.
set -euo pipefail
cd "$(dirname "$0")/.."
KRON_REF=${KRON_REF:-d874cf86d1602a8d89bd2c081b8ccce3a70d37eb}
[ -d vendor/kron ] || git clone https://github.com/MDA2AV/kron.git vendor/kron
git -C vendor/kron checkout -q "$KRON_REF"
