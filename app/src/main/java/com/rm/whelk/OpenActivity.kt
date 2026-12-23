package com.rm.whelk

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.rm.whelk.widget.ForwardToggle
import kotlinx.coroutines.flow.MutableStateFlow

/** Something a widget, shortcut or notification asked for, that waits for the app lock and the vault. */
sealed class Opening {
    data class Connect(val connectionId: String) : Opening()
    data class Show(val sessionId: Int) : Opening()
    data class Forward(val forwardId: String) : Opening()

    companion object {
        /** Handed over here and never in an intent, as other apps can send [MainActivity] any intent. */
        val pending = MutableStateFlow<Opening?>(null)
    }
}

/**
 * Where our own widgets, shortcuts and notifications go. It isn't exported, so nothing else can
 * start it. Shows nothing itself: notes what was asked for and opens [MainActivity] to do it.
 */
class OpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID)
        val opening = when (intent.action) {
            ACTION_CONNECT -> id?.let { Opening.Connect(it) }
            ACTION_FORWARD -> id?.let { Opening.Forward(it) }
            ACTION_SHOW_SESSION -> Opening.Show(intent.getIntExtra(EXTRA_ID, -1))
            else -> null
        }
        if (opening !is Opening.Forward || !ForwardToggle.tapped(this, opening.forwardId)) {
            Opening.pending.value = opening
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        finish()
    }

    companion object {
        const val ACTION_CONNECT = "com.rm.whelk.CONNECT"
        const val ACTION_FORWARD = "com.rm.whelk.FORWARD"
        const val ACTION_SHOW_SESSION = "com.rm.whelk.SHOW_SESSION"
        /** The connection's or forward's id, or the session's number. */
        const val EXTRA_ID = "id"
    }
}
