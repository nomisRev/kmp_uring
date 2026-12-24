package bench

import bench.signals.b_watch_termination
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.pipe
import platform.posix.read

@OptIn(ExperimentalForeignApi::class)
actual fun env(name: String): String? = getenv(name)?.toKString()

// The handler writes a byte to a pipe, which this thread reads.
@OptIn(ExperimentalForeignApi::class)
actual fun awaitTermination(): Unit = memScoped {
    val fds = allocArray<IntVar>(2)
    check(pipe(fds) == 0) { "pipe failed" }
    check(b_watch_termination(fds[1]) == 0) { "sigaction failed" }
    val byte = alloc<ByteVar>()
    while (read(fds[0], byte.ptr, 1u) != 1L) continue
}
