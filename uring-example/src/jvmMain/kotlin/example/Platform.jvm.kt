package example

actual fun env(name: String): String? = System.getenv(name)

actual fun blockThread(millis: Int) = Thread.sleep(millis.toLong())

actual fun exitNow(code: Int): Nothing = kotlin.system.exitProcess(code)

// The JVM handles a signal on a thread of its own, and a second one while it shuts down does nothing.
internal actual fun ignoreFurtherSignals() {}
