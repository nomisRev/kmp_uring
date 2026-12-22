# The command that starts each server inside the image; the repository is mounted at /app.
# JVM_OPTS applies to the three JVM servers alike.
# The Native binaries are those for the machine's architecture.
NATIVE=$([ "$(uname -m)" = x86_64 ] && echo linuxX64 || echo linuxArm64)
SERVERS="uring-native uring-jvm kronos-native kronos-jvm netty-epoll netty-io_uring wasm-wasi"
server_cmd() {
  local jvm="java --enable-native-access=ALL-UNNAMED ${JVM_OPTS:-}"
  case "$1" in
    uring-native) echo "/app/uring-app/build/bin/$NATIVE/releaseExecutable/uring-app.kexe" ;;
    uring-jvm) echo "$jvm -jar /app/uring-app/build/libs/uring-app-all.jar" ;;
    kronos-native) echo "/app/kronos-app/build/bin/$NATIVE/releaseExecutable/kronos-app.kexe" ;;
    kronos-jvm) echo "$jvm -jar /app/kronos-app/build/libs/kronos-app-all.jar" ;;
    netty-epoll) echo "env TRANSPORT=epoll $jvm -jar /app/netty-app/build/libs/netty-app-all.jar" ;;
    netty-io_uring) echo "env TRANSPORT=io_uring $jvm -jar /app/netty-app/build/libs/netty-app-all.jar" ;;
    # This benchmark uses one event loop regardless of THREADS.
    wasm-wasi) echo "wasmtime run -W gc=y,function-references=y,exceptions=y -S preview2=n -S tcplisten=0.0.0.0:8080 --invoke serve /app/wasm-app/build/compileSync/wasmWasi/main/productionExecutable/optimized/uring-bench-wasm-app.wasm" ;;
    *) echo "unknown server $1" >&2; return 1 ;;
  esac
}
