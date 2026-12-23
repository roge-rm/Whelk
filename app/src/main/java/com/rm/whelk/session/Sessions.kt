package com.rm.whelk.session

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import com.rm.whelk.core.Connection
import com.rm.whelk.core.ConnectionType
import com.rm.whelk.core.ForwardKind
import com.rm.whelk.core.Paste
import com.rm.whelk.core.PortForward
import com.rm.whelk.core.SshConnection
import com.rm.whelk.data.RemoteClipboard
import com.rm.whelk.data.Settings
import kotlin.concurrent.thread
import com.rm.whelk.data.Store
import com.rm.whelk.data.TeamReview
import com.rm.whelk.ui.TerminalThemes
import com.rm.whelk.widget.ForwardWidget
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.Closeable
import java.util.concurrent.Executors

enum class SessionState { CONNECTING, OPEN, CLOSED }

/** One open terminal: a connection (or the local shell) and what it's running. */
class Session(
    val id: Int,
    val connection: Connection?,
    val title: String,
) {
    lateinit var terminal: TerminalSession
        internal set
    val state = MutableStateFlow(SessionState.CONNECTING)

    /** The SSH login, once connected, for port forwards. */
    @Volatile var ssh: SshConnection? = null
        internal set

    /** Port forwards running on this session, by forward id. */
    val forwards = MutableStateFlow<Map<String, Closeable>>(emptyMap())
    val forwardErrors = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Ids of the forwards to start once connected. */
    internal val autoForwards: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /** Notify about new output, or output stopping, while it isn't on screen. */
    val notifyActivity = MutableStateFlow(false)
    val notifyQuiet = MutableStateFlow(false)
    lateinit var watch: Watch
        internal set

    /** Closed by the user, so it isn't reconnected. */
    @Volatile internal var userClosed = false
    /** How many reconnects in a row, for the wait before the next. */
    internal var reconnectTries = 0
    /** When the last program notification showed as a toast, to space them out. */
    @Volatile internal var lastToast = 0L
    /** A question about copying to the clipboard is showing or waiting. */
    internal val clipboardAsking = java.util.concurrent.atomic.AtomicBoolean()
    /** Until when, in elapsed time, not to ask about the clipboard after a refusal. */
    @Volatile internal var clipboardQuietUntil = 0L
    /** Times the user refused the forwarded agent, kept across reconnects. */
    @Volatile internal var agentRefusals = 0
    /** "Reconnecting in 5 s" and the like, while waiting to reconnect. */
    val reconnecting = MutableStateFlow<String?>(null)

    fun startForward(f: PortForward) {
        val c = ssh ?: return
        Sessions.io.execute {
            try {
                // The team may have changed it since the session opened.
                val vault = Store.vault.value
                vault.connection(f.connectionId)?.let { TeamReview.confirm(id, it, vault) }
                val handle = when (f.kind) {
                    ForwardKind.LOCAL -> c.localForward(f.bindHost, f.bindPort, f.destHost, f.destPort)
                    ForwardKind.REMOTE -> c.remoteForward(f.bindHost, f.bindPort, f.destHost, f.destPort)
                    ForwardKind.DYNAMIC -> c.dynamicForward(f.bindHost, f.bindPort)
                }
                forwards.update { it + (f.id to handle) }
                forwardErrors.update { it - f.id }
                Sessions.forwardsChanged()
            } catch (e: Exception) {
                forwardErrors.update { it + (f.id to (e.message ?: e.javaClass.simpleName)) }
            }
        }
    }

    fun stopForward(id: String) {
        val handle = forwards.value[id] ?: return
        forwards.update { it - id }
        Sessions.io.execute { runCatching { handle.close() } }
        Sessions.forwardsChanged()
    }

    internal fun stopAllForwards() {
        val all = forwards.value.values.toList()
        forwards.value = emptyMap()
        // Off the main thread, as closing a remote forward tells the server.
        Sessions.io.execute { all.forEach { runCatching { it.close() } } }
        if (all.isNotEmpty()) Sessions.forwardsChanged()
    }

    /** Types text into the session as if from the keyboard. */
    fun type(text: String) {
        Sessions.main.post { if (terminal.isRunning) terminal.write(text) }
    }

    /** Types the snippet that runs on connect, asking for its placeholders. Called from the connecting thread. */
    internal fun typeStartSnippet(s: com.rm.whelk.core.Snippet) {
        val values = HashMap<String, String>()
        for (f in com.rm.whelk.core.Placeholders.fields(s.text)) {
            values[f.name] = Prompts.ask(Ask.Text(id, s.name.ifEmpty { "Snippet" }, "", f.name, secret = false)) ?: return
        }
        val user = Store.vault.value.identity(connection?.identityId)?.username.orEmpty()
        val text = com.rm.whelk.core.Placeholders.fill(s.text, values, connection?.host.orEmpty(), user)
        type(if (s.enter) text + "\r" else text)
    }
}

/** The open sessions, for the whole app. Sessions outlive the screens, kept alive by [SessionService]. */
object Sessions {
    internal val main = Handler(Looper.getMainLooper())
    internal val io = Executors.newCachedThreadPool { Thread(it, "SessionIO").apply { isDaemon = true } }

    private val state = MutableStateFlow<List<Session>>(emptyList())
    val list: StateFlow<List<Session>> = state

    private var nextId = 1
    private lateinit var appContext: Context

    /** Sessions typing into each other: keys typed in one go to all the others in the set. */
    val typingTogether = MutableStateFlow<Set<Int>>(emptySet())

    /** A reconnected session's new id, by its old one, so a screen showing the old one can follow. */
    private val replacedBy = HashMap<Int, Int>()

    fun current(id: Int): Session? {
        var i = id
        repeat(20) { find(i)?.let { return it }; i = replacedBy[i] ?: return null }
        return null
    }

    private val ticker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            for (s in state.value) s.watch.tick(now)
            main.postDelayed(this, 1000)
        }
    }

    /** Starts the once a second check and watching for the network to come back. */
    fun init(context: Context) {
        appContext = context.applicationContext
        main.post(ticker)
        Reconnect.init(appContext)
    }

    /** Called when the screen of a session changes, to redraw the view showing it. */
    var onScreenUpdate: ((TerminalSession) -> Unit)? = null
    var onTitleChange: ((TerminalSession) -> Unit)? = null

    fun find(id: Int) = state.value.firstOrNull { it.id == id }

    fun of(terminal: TerminalSession) = state.value.firstOrNull { it.terminal === terminal }

    /**
     * Opens a session for [connection], or the local shell when null. A session opened in the
     * [background], with no screen to show it, starts at once at a standard size; otherwise it
     * starts when the view sizes it, so the shell's first prompt is drawn at the right width.
     */
    fun open(
        context: Context,
        connection: Connection?,
        forwards: Set<String> = emptySet(),
        background: Boolean = forwards.isNotEmpty(),
        startLog: Boolean = true,
    ): Session {
        appContext = context.applicationContext
        val vault = Store.vault.value
        val type = connection?.type ?: ConnectionType.LOCAL
        val title = connection?.title(vault) ?: "Local shell"
        val session = Session(nextId++, connection, title)
        val rows = Settings.value.scrollback
        session.terminal = when (type) {
            ConnectionType.SSH -> SshTerminal(session, rows, client)
            ConnectionType.MOSH -> MoshStarter.terminal(appContext, session, rows, client)
            ConnectionType.TELNET -> TelnetTerminal(session, rows, client)
            ConnectionType.LOCAL -> localShell(appContext, rows)
            ConnectionType.TCP, ConnectionType.SERIAL, ConnectionType.BLUETOOTH -> LineTerminal(appContext, session, rows, client)
        }
        session.terminal.mSessionName = title
        session.watch = Watch(session)
        session.terminal.mOutputListener = session.watch
        session.terminal.mInputListener = TerminalSession.InputListener { data, off, count ->
            // Called on the main thread from the view.
            val together = typingTogether.value
            if (session.id in together) {
                val bytes = data.copyOfRange(off, off + count)
                for (other in state.value) if (other.id != session.id && other.id in together && other.terminal.isRunning) other.terminal.write(bytes, 0, bytes.size)
            }
        }
        if (startLog) Settings.value.logFolder?.let { folder -> Logs.startInFolder(appContext, session, folder) }
        if (connection != null) {
            Store.touch(connection)
            vault.liveForwards().filter { it.connectionId == connection.id && it.autoStart }
                .forEach { session.autoForwards += it.id }
            session.autoForwards += forwards
        }
        if (type == ConnectionType.LOCAL) session.state.value = SessionState.OPEN
        state.update { it + session }
        // The emulator takes its colours from the shared scheme when it's made.
        TerminalThemes.apply(TerminalThemes.named(connection?.theme ?: Settings.value.theme))
        if (background) session.terminal.updateSize(80, 24, 1, 1)
        SessionService.update(appContext)
        return session
    }

    /** Disconnects and forgets the session. */
    fun close(session: Session) {
        session.userClosed = true
        session.watch.stopLog()
        Reconnect.cancel(session)
        typingTogether.update { it - session.id }
        Prompts.cancel(session.id)
        session.stopAllForwards()
        if (session.terminal.isRunning) session.terminal.finishIfRunning()
        state.update { it - session }
        SessionService.update(appContext)
    }

    fun closeAll() {
        state.value.toList().forEach { close(it) }
    }

    /**
     * Opens the session again after it closed, in the same place in the list. What was on screen
     * comes along as plain text, and so does a log being written.
     */
    fun reconnect(context: Context, session: Session): Session {
        session.userClosed = true
        Reconnect.cancel(session)
        val before = session.terminal.emulator?.screen?.transcriptTextWithoutJoinedLines
        val fresh = open(context, session.connection, session.autoForwards.toSet(), background = true, startLog = session.watch.logging == null)
        if (!before.isNullOrBlank()) fresh.terminal.show(before.replace("\n", "\r\n") + "\r\n")
        fresh.reconnectTries = session.reconnectTries
        fresh.clipboardQuietUntil = session.clipboardQuietUntil
        fresh.agentRefusals = session.agentRefusals
        fresh.notifyActivity.value = session.notifyActivity.value
        fresh.notifyQuiet.value = session.notifyQuiet.value
        fresh.watch.adoptLog(session.watch)
        replacedBy[session.id] = fresh.id
        typingTogether.update { if (session.id in it) it - session.id + fresh.id else it }
        state.update { list ->
            val without = list - fresh
            val i = without.indexOf(session)
            if (i < 0) list else without.toMutableList().also { it[i] = fresh }
        }
        session.stopAllForwards()
        Prompts.cancel(session.id)
        SessionService.update(appContext)
        return fresh
    }

    /** Updates the notification and the forward widgets. Safe from any thread. */
    internal fun forwardsChanged() {
        main.post {
            SessionService.update(appContext)
            ForwardWidget.refreshAll(appContext)
        }
    }

    internal fun changed() {
        state.update { it.toList() }
        SessionService.update(appContext)
    }

    /**
     * Cleans text and pastes it, bracketed if the program asked for that. Several lines into a
     * program that didn't ask for bracketing would each run, so that asks first. With several
     * sessions typing together, one such program is enough to ask.
     */
    fun paste(session: TerminalSession, raw: String) {
        val text = Paste.clean(raw, Settings.value.straightenPaste)
        if (text.isEmpty()) return
        val lines = text.count { it == '\n' } + 1
        val s = of(session)
        val together = typingTogether.value
        val targets = if (s == null || s.id !in together) listOf(session)
        else listOf(session) + state.value.filter { it.id != s.id && it.id in together && it.terminal.isRunning }.map { it.terminal }
        if (lines > 1 && s != null && Settings.value.askMultilinePaste && targets.any { it.emulator?.isBracketedPasteMode == false }) {
            thread(name = "PasteAsk") {
                val ok = Prompts.ask(Ask.Confirm(s.id, "Paste $lines lines?", "Each line runs as soon as it's pasted.", "Paste", "Cancel")) == "yes"
                if (ok) main.post { targets.forEach { it.emulator?.paste(text) } }
            }
            return
        }
        targets.forEach { it.emulator?.paste(text) }
    }

    private fun localShell(context: Context, rows: Int): TerminalSession {
        val home = context.filesDir.absolutePath
        val env = arrayOf(
            "TERM=${Settings.value.terminalType}",
            "HOME=$home",
            "PATH=" + (System.getenv("PATH") ?: "/system/bin"),
            "ANDROID_ROOT=" + (System.getenv("ANDROID_ROOT") ?: "/system"),
            "ANDROID_DATA=" + (System.getenv("ANDROID_DATA") ?: "/data"),
            "TMPDIR=" + context.cacheDir.absolutePath,
        )
        return com.termux.terminal.ProcessSession("/system/bin/sh", home, arrayOf("-sh"), env, rows, client)
    }

    val client = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            onScreenUpdate?.invoke(changedSession)
        }

        override fun onTitleChanged(changedSession: TerminalSession) {
            onTitleChange?.invoke(changedSession)
        }

        override fun onSessionFinished(finishedSession: TerminalSession) {
            val s = of(finishedSession) ?: return
            // A login that timed out or was dropped leaves its question showing.
            if (s.state.value == SessionState.CONNECTING) Prompts.cancel(s.id)
            s.state.value = SessionState.CLOSED
            s.stopAllForwards()
            changed()
            // Reconnect after a drop, but not after a cancel, or when a new session never got through.
            val stream = finishedSession as? com.termux.terminal.StreamSession
            val cancelled = generateSequence<Throwable>(stream?.mError) { it.cause }
                .any { it is com.rm.whelk.core.CancelledException || it.message == "Cancelled" }
            // A cancelled login closes the session, so nothing is left offering to reconnect.
            if (cancelled && !s.userClosed) {
                main.post { close(s) }
                return
            }
            val neverConnected = stream?.mConnectFailed == true && s.reconnectTries == 0
            val dropped = stream?.mEndedWithError == true && !cancelled && !neverConnected
            if (dropped && !s.userClosed) {
                if (Settings.value.autoReconnect) Reconnect.schedule(s)
                else if (Alerts.away(s)) Alerts.post(s, Alerts.KIND_DROPPED, s.title, "Disconnected")
            }
        }

        // A program's notifications always start with the session's name, so they can't pass for the system's.
        override fun onNotify(session: TerminalSession, title: String, body: String) {
            val s = of(session) ?: return
            val heading = if (title.isEmpty()) s.title else "${s.title}: $title"
            if (Alerts.away(s)) {
                Alerts.post(s, Alerts.KIND_PROGRAM, heading, body.ifEmpty { title })
            } else {
                val now = System.currentTimeMillis()
                if (now - s.lastToast < 10_000) return
                s.lastToast = now
                main.post { android.widget.Toast.makeText(appContext, listOf(heading, body).filter { it.isNotEmpty() }.joinToString(": "), android.widget.Toast.LENGTH_LONG).show() }
            }
        }

        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            val cm = appContext.getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("Terminal", text))
        }

        override fun onRemoteCopyToClipboard(session: TerminalSession, text: String) {
            val s = of(session) ?: return
            when (Settings.value.remoteClipboard) {
                RemoteClipboard.OFF -> return
                RemoteClipboard.ALLOW -> onCopyTextToClipboard(session, text)
                // One question at a time per session. Text that comes while it's waiting is dropped, so
                // what's copied is what the question shows, all of it.
                RemoteClipboard.ASK -> {
                    if (SystemClock.elapsedRealtime() < s.clipboardQuietUntil || !s.clipboardAsking.compareAndSet(false, true)) return
                    io.execute {
                        try {
                            val ok = Prompts.ask(Ask.Confirm(s.id, "Copy to the clipboard?", "${s.title} wants to copy this:\n\n$text", "Copy")) == "yes"
                            if (ok) main.post { onCopyTextToClipboard(session, text) }
                            else s.clipboardQuietUntil = SystemClock.elapsedRealtime() + 10_000
                        } finally {
                            s.clipboardAsking.set(false)
                        }
                    }
                }
            }
        }

        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val cm = appContext.getSystemService(ClipboardManager::class.java)
            val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return
            // The plain text, never the styled or HTML form a web page puts beside it.
            val raw = item.text?.toString()
                ?: item.htmlText?.let { android.text.Html.fromHtml(it, android.text.Html.FROM_HTML_MODE_COMPACT).toString() }
                ?: item.coerceToText(appContext)?.toString()
                ?: return
            paste(session, raw)
        }

        override fun onBell(session: TerminalSession) {
            of(session)?.let { s -> if (Settings.value.notifyBell && Alerts.away(s)) Alerts.post(s, Alerts.KIND_BELL, s.title, "Bell") }
            if (!Settings.value.vibrateOnBell) return
            val v = appContext.getSystemService(Vibrator::class.java) ?: return
            v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
        }

        override fun onColorsChanged(session: TerminalSession) {
            onScreenUpdate?.invoke(session)
        }

        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String, message: String) { android.util.Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { android.util.Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) {}
        override fun logDebug(tag: String, message: String) {}
        override fun logVerbose(tag: String, message: String) {}
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { android.util.Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { android.util.Log.e(tag, "", e) }
    }
}
