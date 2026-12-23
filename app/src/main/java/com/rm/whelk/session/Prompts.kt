package com.rm.whelk.session

import com.rm.whelk.core.HostKeyCheck
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking

/** A question for the user from a connecting session. */
sealed class Ask {
    abstract val sessionId: Int

    data class HostKey(override val sessionId: Int, val check: HostKeyCheck) : Ask()

    data class Confirm(
        override val sessionId: Int,
        val title: String,
        val message: String,
        val yes: String,
        val no: String = "Deny",
    ) : Ask()

    data class Text(
        override val sessionId: Int,
        val title: String,
        val message: String,
        val label: String,
        val secret: Boolean,
    ) : Ask()
}

class Pending(val ask: Ask) {
    internal val answer = CompletableDeferred<String?>()
}

/**
 * Questions waiting for the user. Sessions ask from their own threads and block; the UI shows the
 * first waiting question and answers it. Security keys and phone keys have dialogs of their own, and
 * go through [during] to be cancelled and alerted the same way.
 */
object Prompts {
    private val state = MutableStateFlow<List<Pending>>(emptyList())
    val pending: StateFlow<List<Pending>> = state

    /** Ids that were cancelled. Each session, file browser and key copy has an id of its own, never used again. */
    private val closed = HashSet<Int>()

    /** Blocks until answered. Null means cancelled, or that the session has closed. */
    fun ask(ask: Ask): String? {
        val p = Pending(ask)
        return during(ask.sessionId, { state.value += p }, { state.value -= p }, { p.answer.complete(null) }) {
            runBlocking { p.answer.await() }
        }
    }

    private class Waiting(val sessionId: Int, val cancel: () -> Unit)
    private val waiting = ArrayList<Waiting>()

    /**
     * Runs [show], blocks in [wait], then runs [hide]. [cancel] has to end the wait, and is called if the
     * session closes. Null without showing anything if it already has. [show] can throw to give up.
     */
    internal fun <T> during(sessionId: Int, show: () -> Unit, hide: () -> Unit, cancel: () -> Unit, wait: () -> T): T? {
        val w = Waiting(sessionId, cancel)
        synchronized(this) {
            if (sessionId in closed) return null
            show()
            waiting += w
            if (!Alerts.appVisible) Alerts.questionWaiting()
        }
        return try {
            wait()
        } finally {
            synchronized(this) {
                hide()
                waiting -= w
                if (waiting.isEmpty()) Alerts.questionsAnswered()
            }
        }
    }

    fun answer(p: Pending, value: String?) {
        p.answer.complete(value)
    }

    /** Cancels everything a session is waiting on, and anything it asks later, when it closes. */
    fun cancel(sessionId: Int): Unit = synchronized(this) {
        closed += sessionId
        waiting.filter { it.sessionId == sessionId }.forEach { it.cancel() }
    }
}
