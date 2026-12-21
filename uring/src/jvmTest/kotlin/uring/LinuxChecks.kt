package uring

import java.net.ConnectException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// Run against the packaged JAR, not exploded Gradle classes (scripts/check-uring.sh).
fun main() {
    val backend = Class.forName("uring.Backend").getResource("Backend.class").toString()
    println("Java ${Runtime.version()} $backend")
    // Deliberately fill the CQ before draining. Successful submits, overflow
    // and spill must give us exactly one CQE per NOP.
    val ring = Ring(4)
    try {
        val seen = BooleanArray(2048)
        repeat(seen.size) { ring.prepare(Uring.OP_NOP, -1, it.toLong()) }
        var remaining = seen.size
        while (remaining > 0) {
            ring.enter(1)
            remaining -= ring.drain { data, res, _ ->
                check(res == 0 && !seen[data.toInt()])
                seen[data.toInt()] = true
            }
        }
    } finally {
        ring.close()
    }

    val mem = NativeMemory.allocate(4096)
    try {
        val bytes = ByteArray(256) { it.toByte() }
        copyToNative(bytes, 0, mem, 256)
        copyMemory(mem, mem + 1, 255)
        copyMemory(mem + 1, mem, 255)
        val actual = ByteArray(255)
        copyFromNative(mem, actual, 0, 255)
        check(actual.contentEquals(bytes.copyOf(255)))
        check(runCatching { copyFromNative(mem, actual, 1, 255) }.isFailure)
    } finally {
        NativeMemory.free(mem, 4096)
    }
    check(runCatching { UringConfig(recvBuffers = 3) }.isFailure)
    ServerSocket(0).use { occupied ->
        val server = Server(UringConfig(port = occupied.localPort, recvBuffers = 2)) {}.start()
        check(runCatching { server.join() }.exceptionOrNull() is UringException)
    }
    val port = 18181
    val config = UringConfig(port = port, ringEntries = 4, recvBuffers = 2, recvBufferSize = 128)
    fun connect(): Socket {
        repeat(300) {
            try {
                return Socket("127.0.0.1", port).apply { soTimeout = 5000 }
            } catch (_: ConnectException) {
                Thread.sleep(10)
            }
        }
        error("Listener did not start")
    }
    val payload = ByteArray(8192) { it.toByte() }
    repeat(5) {
        val stalled = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val failed = AtomicReference<Throwable>()
        var index = 0
        val server = Server(config) { c ->
            try {
                val owner = Thread.currentThread()
                when (++index) {
                    1 -> {
                        check(withTimeoutOrNull(5) { c.receive() } == null)
                        coroutineScope {
                            repeat(128) { launch { delay(2) } }
                        }
                        withContext(Dispatchers.Default) {
                            check(runCatching { c.reserve(1) }.isFailure)
                            Thread.sleep(10)
                        }
                        check(Thread.currentThread() === owner)
                        check(runCatching { c.release() }.isFailure)
                        check(runCatching { c.commit(1) }.isFailure)
                        check(runCatching { c.reserve(-1) }.isFailure)
                        c.write(byteArrayOf(42))
                        c.flush()
                        while (c.receive()) {
                            val n = c.chunkLength
                            copyMemory(c.chunkAddress, c.reserve(n), n)
                            c.commit(n)
                            c.release()
                            c.flush()
                        }
                    }
                    2 -> {
                        repeat(1024) { c.write(payload) }
                        check(withTimeoutOrNull(30) { c.flush() } == null)
                        check(runCatching { c.reserve(1) }.isFailure)
                        stalled.countDown()
                    }
                    else -> {
                        waiting.countDown()
                        c.receive()
                    }
                }
            } catch (e: Exception) {
                if (e !is java.util.concurrent.CancellationException) failed.set(e)
            }
        }.start()
        try {
            connect().use { socket ->
                check(socket.getInputStream().read() == 42)
                socket.getOutputStream().write(payload)
                socket.shutdownOutput()
                check(socket.getInputStream().readBytes().contentEquals(payload))
            }
            connect().use {
                check(stalled.await(5, TimeUnit.SECONDS))
                connect().use {
                    check(waiting.await(5, TimeUnit.SECONDS))
                    server.cancel()
                    server.join()
                }
            }
        } finally {
            server.cancel()
            failed.get()?.let { throw it }
        }
    }
    // Let an active request finish, or escalate the drain while it is suspended.
    // A second idle connection gives us an acknowledgement from the owner loop.
    for (escalate in listOf(false, true)) {
        val entered = CountDownLatch(1)
        val idle = CountDownLatch(1)
        val release = CompletableDeferred<Unit>()
        val finalized = AtomicInteger()
        var first = true
        val server = Server(config) { c ->
            if (first) {
                first = false
                val context = currentCoroutineContext()
                check(context.job === c.job)
                CoroutineScope(context).launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        if (escalate) awaitCancellation() else release.await()
                    } finally {
                        withContext(NonCancellable) {
                            delay(25)
                            finalized.incrementAndGet()
                        }
                    }
                }
                try {
                    entered.countDown()
                    if (escalate) c.receive() else release.await()
                    c.write(byteArrayOf(42))
                    c.flush()
                } finally {
                    withContext(NonCancellable) {
                        delay(2)
                        finalized.incrementAndGet()
                    }
                }
            } else {
                idle.countDown()
                if (!c.receive(stopOnShutdown = true)) finalized.incrementAndGet()
            }
        }.start()
        connect().use { active ->
            check(entered.await(5, TimeUnit.SECONDS))
            connect().use { keepAlive ->
                check(idle.await(5, TimeUnit.SECONDS))
                server.complete()
                check(keepAlive.getInputStream().read() == -1)
                check(finalized.get() == 1)
                if (escalate) server.cancel() else release.complete(Unit)
                server.complete()
                server.join()
                check(finalized.get() == 3)
                check(active.getInputStream().read() == if (escalate) -1 else 42)
            }
        }
    }

    // Queue a successful read wakeup and then cancel in the same event-loop turn.
    // The queued continuation must observe cancellation before returning to the handler.
    run {
        val cancelled = CountDownLatch(1)
        val server = Server(config) { c ->
            val context = currentCoroutineContext()
            CoroutineScope(context).launch {
                c.endOfInput(0)
                context.job.cancel()
            }
            try {
                c.receive()
            } catch (e: CancellationException) {
                cancelled.countDown()
                throw e
            }
        }.start()
        connect().use {
            check(cancelled.await(5, TimeUnit.SECONDS))
            server.complete()
            server.join()
        }
    }

    // Cancel a connection Job from outside the proactor with a read or a large send outstanding.
    for (write in listOf(false, true)) {
        val parked = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val job = AtomicReference<Job>()
        val server = Server(config) { c ->
            job.set(currentCoroutineContext().job)
            if (write) repeat(1024) { c.write(payload) }
            CoroutineScope(currentCoroutineContext()).launch { parked.countDown() }
            try {
                if (write) c.flush() else c.receive()
            } catch (e: CancellationException) {
                cancelled.countDown()
                throw e
            }
        }.start()
        connect().use {
            check(parked.await(5, TimeUnit.SECONDS))
            job.get().cancel()
            check(cancelled.await(5, TimeUnit.SECONDS))
            server.complete()
            server.join()
        }
    }

    // stop: a handler that ends within the grace period is let be, one that does not is cancelled, and one that
    // blocks its thread is reported at the timeout.
    for (case in listOf("ends", "waits", "blocks")) {
        val entered = CountDownLatch(1)
        val cancelled = AtomicInteger()
        val server = Server(config) { c ->
            entered.countDown()
            try {
                when (case) {
                    "ends" -> delay(100)
                    "waits" -> awaitCancellation()
                    else -> Thread.sleep(1000)
                }
                c.write(byteArrayOf(42))
                c.flush()
            } catch (e: CancellationException) {
                cancelled.incrementAndGet()
                throw e
            }
        }.start()
        connect().use { socket ->
            check(entered.await(5, TimeUnit.SECONDS))
            runBlocking {
                val took = measureTime {
                    when (case) {
                        "ends" -> check(server.stop(5.seconds))
                        "waits" -> check(server.stop(200.milliseconds, 5.seconds))
                        else -> check(!server.stop(100.milliseconds, 200.milliseconds))
                    }
                }
                check(took in (if (case == "ends") 50 else 200).milliseconds..900.milliseconds) { "$case took $took" }
                if (case == "blocks") check(server.stop(1.seconds, 5.seconds))
                check(server.stop()) // again, at once
            }
            check(cancelled.get() == if (case == "ends") 0 else 1) { case }
            // The one that blocks had queued its send: a cancelled flush may still reach the peer.
            if (case != "blocks") check(socket.getInputStream().read() == if (case == "ends") 42 else -1) { case }
        }
        server.join()
        check(runCatching { connectOnce(port) }.exceptionOrNull() is ConnectException)
    }
    runBlocking {
        val server = Server(config) {}
        check(server.stop())
        check(runCatching { server.start() }.isFailure)
    }

    // Work for a proactor that has stopped, or that failed, is cancelled and cleans up elsewhere. Nothing hangs.
    for (fails in listOf(false, true)) {
        val entered = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val dispatcher = AtomicReference<ContinuationInterceptor>()
        val detached = AtomicReference<Job>()
        val timed = AtomicReference<Job>()
        val cleaned = AtomicInteger()
        val server = Server(config) { c ->
            val on = currentCoroutineContext()[ContinuationInterceptor]!!
            dispatcher.set(on)
            detached.set(CoroutineScope(on).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    delay(60_000)
                } finally {
                    cleaned.incrementAndGet()
                    withContext(NonCancellable) { delay(5) } // cut short, as on a closed executor
                }
            })
            timed.set(CoroutineScope(on).launch(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(60_000) { CompletableDeferred<Unit>().await() }
            })
            entered.countDown()
            try {
                if (fails) c.receive()
            } finally {
                ended.countDown()
            }
        }.start()
        connect().use {
            check(entered.await(5, TimeUnit.SECONDS))
            if (fails) {
                (dispatcher.get() as Proactor).post { error("broken") }
                check(runCatching { server.join() }.exceptionOrNull()?.message == "broken")
                check(runCatching { runBlocking { server.stop() } }.exceptionOrNull()?.message == "broken")
            } else runBlocking { check(server.stop()) }
            check(ended.await(5, TimeUnit.SECONDS))
        }
        runBlocking {
            check(withTimeoutOrNull(5000) { detached.get().join(); timed.get().join() } != null)
            check(cleaned.get() == 1 && detached.get().isCancelled && timed.get().isCancelled) {
                "fails $fails, cleaned $cleaned, detached ${detached.get()}, timed ${timed.get()}"
            }
            val late = CoroutineScope(dispatcher.get()).launch { error("must not run") }
            check(withTimeoutOrNull(5000) { late.join() } != null && late.isCancelled)
        }
    }

    // Work posted from other threads while the proactor stops either runs or is cancelled.
    repeat(50) {
        val dispatcher = CompletableDeferred<ContinuationInterceptor>()
        val server = Server(config) { dispatcher.complete(currentCoroutineContext()[ContinuationInterceptor]!!) }.start()
        connect().close()
        runBlocking {
            val scope = CoroutineScope(dispatcher.await())
            val jobs = List(4) {
                scope.launch(Dispatchers.Default) { while (true) withContext(dispatcher.await()) {} }
            }
            check(server.stop(5.seconds, 5.seconds))
            check(withTimeoutOrNull(5000) { jobs.forEach { it.join() } } != null)
        }
    }
    println("Linux checks passed")
}

private fun connectOnce(port: Int) = Socket("127.0.0.1", port).close()
