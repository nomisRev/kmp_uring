package example

import arrow.fx.coroutines.ResourceScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.milliseconds

expect fun env(name: String): String?

expect fun blockThread(millis: Int)

expect fun exitNow(code: Int): Nothing

/** Stands in for a connection pool. */
class Database {
    @Volatile
    private var open = true

    suspend fun find(id: Int): String? {
        delay(1.milliseconds)
        check(open) { "the database is closed" }
        return if (id == 42) "Ada" else null
    }

    fun close() {
        open = false
        println("database closed")
    }
}

suspend fun ResourceScope.database(): Database =
    install({ Database().also { println("database open") } }) { database, _ -> database.close() }

/**
 * A scope for work that no response waits for. Its place among the resources says what the work can use: everything
 * installed before it. Its release lets the work finish for [timeout], and then cancels it.
 */
suspend fun ResourceScope.background(timeout: Duration = 5.seconds): CoroutineScope {
    val job = SupervisorJob()
    return install({ CoroutineScope(Dispatchers.Default + job) }) { _, _ ->
        job.complete()
        withTimeoutOrNull(timeout) { job.join() } ?: job.cancelAndJoin()
        println("background work ended")
    }
}
