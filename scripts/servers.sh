# The command that starts each server inside the image; the repository is mounted at /app.
# JVM_OPTS applies to the three JVM servers alike.
SERVERS="uring-native uring-jvm kronos-native kronos-jvm netty-epoll netty-io_uring wasm-wasi"
server_cmd() {
  local jvm="java --enable-native-access=ALL-UNNAMED ${JVM_OPTS:-}"
  case "$1" in
    uring-native) echo "/app/uring-app/build/bin/linuxArm64/releaseExecutable/uring-app.kexe" ;;
    uring-jvm) echo "$jvm -jar /app/uring-app/build/libs/uring-app-all.jar" ;;
    uring-jni) echo "$jvm -Djdk.util.jar.version=17 -jar /app/uring-app/build/libs/uring-app-all.jar" ;;
    kronos-native) echo "/app/kronos-app/build/bin/linuxArm64/releaseExecutable/kronos-app.kexe" ;;
    kronos-jvm) echo "$jvm -jar /app/kronos-app/build/libs/kronos-app-all.jar" ;;
    netty-epoll) echo "env TRANSPORT=epoll $jvm -jar /app/netty-app/build/libs/netty-app-all.jar" ;;
    netty-io_uring) echo "env TRANSPORT=io_uring $jvm -jar /app/netty-app/build/libs/netty-app-all.jar" ;;
    # One thread whatever THREADS says: WASI preview 1 has none.
    wasm-wasi) echo "wasmtime run -W gc=y,function-references=y,exceptions=y -S preview2=n -S tcplisten=0.0.0.0:8080 --invoke serve /app/wasm-app/build/compileSync/wasmWasi/main/productionExecutable/optimized/uring-bench-wasm-app.wasm" ;;
    *) echo "unknown server $1" >&2; return 1 ;;
  esac
}
