package example

import example.signals.handle_only_first
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.getenv
import platform.posix.usleep

@OptIn(ExperimentalForeignApi::class)
actual fun env(name: String): String? = getenv(name)?.toKString()

actual fun blockThread(millis: Int) {
    val _ = usleep(millis.toUInt() * 1000u)
}

actual fun exitNow(code: Int): Nothing = kotlin.system.exitProcess(code)

@OptIn(ExperimentalForeignApi::class)
internal actual fun ignoreFurtherSignals() {
    for (signal in listOf(SIGINT, SIGTERM)) check(handle_only_first(signal) == 0) { "sigaction failed" }
}
