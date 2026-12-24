package bench

import java.util.concurrent.CountDownLatch
import sun.misc.Signal

actual fun env(name: String): String? = System.getenv(name)

actual fun awaitTermination() {
    val signalled = CountDownLatch(1)
    for (name in listOf("TERM", "INT")) Signal.handle(Signal(name)) { signalled.countDown() }
    signalled.await()
}
