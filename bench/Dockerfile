# One image for the servers and the load generators; containers pin them to separate CPUs.
FROM eclipse-temurin:25-jdk-noble
RUN apt-get update && apt-get install -y --no-install-recommends wrk curl procps util-linux ca-certificates jq \
    && rm -rf /var/lib/apt/lists/*
ARG OHA_VERSION=1.8.0
RUN arch=$(dpkg --print-architecture) \
    && curl -fsSL -o /usr/local/bin/oha "https://github.com/hatoo/oha/releases/download/v${OHA_VERSION}/oha-linux-${arch}" \
    && chmod +x /usr/local/bin/oha && oha --version
# The wasm-wasi benchmark needs the legacy Preview 1 socket implementation
# (-S preview2=n -S tcplisten), removed in Wasmtime 47.
ARG WASMTIME_VERSION=45.0.0
RUN apt-get update && apt-get install -y --no-install-recommends xz-utils && rm -rf /var/lib/apt/lists/* \
    && arch=$(uname -m) \
    && curl -fsSL "https://github.com/bytecodealliance/wasmtime/releases/download/v${WASMTIME_VERSION}/wasmtime-v${WASMTIME_VERSION}-${arch}-linux.tar.xz" \
       | tar -xJ -C /opt && ln -s /opt/wasmtime-v${WASMTIME_VERSION}-${arch}-linux/wasmtime /usr/local/bin/wasmtime && wasmtime --version
# h2load, for scripts/soak.sh.
RUN apt-get update && apt-get install -y --no-install-recommends nghttp2-client && rm -rf /var/lib/apt/lists/* && h2load --version
