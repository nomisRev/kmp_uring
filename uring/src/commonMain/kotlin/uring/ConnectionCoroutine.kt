package uring

import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.AbstractCoroutine
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.handleCoroutineException

/**
 * One child Job and completion for the whole connection. Only its own sequential body can use
 * the single wait slot. Other contexts (including timeouts and children) use cancellable continuations.
 */
@OptIn(InternalCoroutinesApi::class)
internal class ConnectionCoroutine(
    parent: CoroutineContext,
    private val owner: Proactor,
    private val connection: TcpConnection,
) : AbstractCoroutine<Unit>(parent, initParentJob = true, active = true) {
    private var waiting: Continuation<Unit>? = null

    fun checkActive() {
        if (!isActive) throw getCancellationException()
    }

    fun park(continuation: Continuation<Unit>) {
        check(waiting == null)
        waiting = continuation
    }

    // Only the owner touches the slot. Consume it before queueing a resume, even for
    // multiple CQEs in one batch or a racing cancellation. The caller checks cancellation
    // again after dispatch, before consuming input or reporting a successful flush.
    // Keep result explicit. Kotlin/Native boxes Result in the default-argument stub.
    fun wake(result: Result<Unit>) {
        val continuation = waiting ?: return
        waiting = null
        continuation.resumeWith(result)
    }

    override fun onCancelling(cause: Throwable?) {
        if (cause != null) owner.post(Proactor.OwnTask { wake(Result.success(Unit)) })
    }

    override fun handleJobException(exception: Throwable): Boolean {
        handleCoroutineException(context, exception)
        return true
    }

    override fun onCompleted(value: Unit) = finish(completed = true)
    override fun onCancelled(cause: Throwable, handled: Boolean) = finish(completed = false)

    // The last child may finish on another dispatcher.
    private fun finish(completed: Boolean) {
        if (currentProactor === owner) connection.finish(completed)
        else owner.post(Proactor.OwnTask { connection.finish(completed) })
    }
}
