package com.rm.whelk.widget

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.RemoteViews
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.rm.whelk.OpenActivity
import com.rm.whelk.R
import com.rm.whelk.data.Lock
import com.rm.whelk.data.Store
import com.rm.whelk.session.SessionState
import com.rm.whelk.session.Sessions
import com.rm.whelk.ui.WhelkTheme
import com.rm.whelk.ui.combinedClickableCompat

/** Which connection or forward each widget is for, by widget id. */
object WidgetPrefs {
    private fun prefs(context: Context) = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
    fun get(context: Context, widgetId: Int): String? = prefs(context).getString("w$widgetId", null)
    fun set(context: Context, widgetId: Int, itemId: String) = prefs(context).edit().putString("w$widgetId", itemId).apply()
    fun remove(context: Context, widgetId: Int) = prefs(context).edit().remove("w$widgetId").apply()
}

/** Opens a connection in a new session. */
class ConnectionWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) draw(context, manager, id)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) WidgetPrefs.remove(context, id)
    }

    companion object {
        fun draw(context: Context, manager: AppWidgetManager, widgetId: Int) {
            if (!Store.isOpen) return
            val vault = Store.vault.value
            val c = vault.connection(WidgetPrefs.get(context, widgetId))
            val views = RemoteViews(context.packageName, R.layout.widget)
            views.setTextViewText(R.id.widget_label, c?.title(vault) ?: "Gone")
            val open = Intent(context, OpenActivity::class.java)
                .setAction(OpenActivity.ACTION_CONNECT)
                .putExtra(OpenActivity.EXTRA_ID, c?.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            views.setOnClickPendingIntent(
                R.id.widget_root,
                PendingIntent.getActivity(context, widgetId, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
            manager.updateAppWidget(widgetId, views)
        }

        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in manager.getAppWidgetIds(ComponentName(context, ConnectionWidget::class.java))) draw(context, manager, id)
        }
    }
}

/** Starts or stops a port forward, connecting in the background if needed. */
class ForwardWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        for (id in ids) draw(context, manager, id)
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        for (id in ids) WidgetPrefs.remove(context, id)
    }

    companion object {
        fun draw(context: Context, manager: AppWidgetManager, widgetId: Int) {
            if (!Store.isOpen) return
            val f = Store.vault.value.forward(WidgetPrefs.get(context, widgetId))
            val running = f != null && Sessions.list.value.any { it.forwards.value.containsKey(f.id) }
            val views = RemoteViews(context.packageName, R.layout.widget)
            views.setTextViewText(R.id.widget_label, f?.title() ?: "Gone")
            views.setInt(R.id.widget_root, "setBackgroundResource", if (running) R.drawable.widget_background_on else R.drawable.widget_background)
            val toggle = Intent(context, OpenActivity::class.java)
                .setAction(OpenActivity.ACTION_FORWARD)
                .putExtra(OpenActivity.EXTRA_ID, f?.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            views.setOnClickPendingIntent(
                R.id.widget_root,
                PendingIntent.getActivity(context, widgetId, toggle, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
            )
            manager.updateAppWidget(widgetId, views)
        }

        /** Redraws every forward widget, after a forward starts or stops. */
        fun refreshAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            for (id in manager.getAppWidgetIds(ComponentName(context, ForwardWidget::class.java))) draw(context, manager, id)
        }
    }
}

/** Starts and stops a widget's port forward. */
object ForwardToggle {
    /**
     * A tap on the widget. False when the app has to be opened first, as the vault isn't open or
     * starting the forward has to wait for the app lock.
     */
    fun tapped(context: Context, forwardId: String): Boolean {
        if (!Store.isOpen) return false
        val running = Sessions.list.value.firstOrNull { it.forwards.value.containsKey(forwardId) }
        when {
            running != null -> running.stopForward(forwardId)
            Lock.needsUnlock() -> return false
            else -> start(context, forwardId)
        }
        return true
    }

    /** Starts the forward if it isn't running, connecting in the background if needed. */
    fun start(context: Context, forwardId: String) {
        val f = Store.vault.value.forward(forwardId) ?: return
        val conn = Store.vault.value.connection(f.connectionId) ?: return
        val session = Sessions.list.value.firstOrNull { it.connection?.id == conn.id && it.state.value != SessionState.CLOSED }
        when {
            session == null -> Sessions.open(context, conn, setOf(f.id))
            session.forwards.value.containsKey(f.id) -> return
            session.ssh != null -> session.startForward(f)
            else -> session.autoForwards += f.id
        }
    }
}

/** Picks the connection or forward when a widget is added. */
class WidgetSetup : androidx.fragment.app.FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        setResult(Activity.RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        val manager = AppWidgetManager.getInstance(this)
        // Only for one of our own widgets being added, as any app can start this screen.
        val provider = manager.getAppWidgetInfo(widgetId)?.provider
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID || provider?.packageName != packageName) {
            finish()
            return
        }
        // With the app lock on, the list waits for the fingerprint or screen lock, and stays out of screenshots.
        if (com.rm.whelk.data.Settings.value.lockAfter >= 0) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            val prompt = androidx.biometric.BiometricPrompt(this, androidx.core.content.ContextCompat.getMainExecutor(this),
                object : androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: androidx.biometric.BiometricPrompt.AuthenticationResult) = show(widgetId, provider)
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = finish()
                })
            prompt.authenticate(
                androidx.biometric.BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Unlock Whelk")
                    .setAllowedAuthenticators(androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK or androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    .build(),
            )
        } else {
            show(widgetId, provider)
        }
    }

    private fun show(widgetId: Int, provider: ComponentName) {
        val manager = AppWidgetManager.getInstance(this)
        val forForward = provider.className == ForwardWidget::class.java.name
        val opened = Store.isOpen
        val vault = Store.vault.value
        val items: List<Pair<String, String>> = if (forForward) {
            vault.liveForwards().map { it.id to it.title() }
        } else {
            vault.liveConnections().map { it.id to it.title(vault) }
        }.sortedBy { it.second.lowercase() }

        setContent {
            WhelkTheme {
                Surface(Modifier.fillMaxSize()) {
                    LazyColumn {
                        item {
                            Text(
                                if (forForward) "Port forward for the widget" else "Connection for the widget",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                        if (items.isEmpty()) item { Text(if (!opened) "Couldn't open your saved connections. Open Whelk to try again." else if (forForward) "No port forwards yet." else "No connections yet.", Modifier.padding(16.dp)) }
                        items(items) { (id, title) ->
                            ListItem(
                                headlineContent = { Text(title) },
                                modifier = Modifier.combinedClickableCompat(onClick = {
                                    WidgetPrefs.set(this@WidgetSetup, widgetId, id)
                                    if (forForward) ForwardWidget.draw(this@WidgetSetup, manager, widgetId)
                                    else ConnectionWidget.draw(this@WidgetSetup, manager, widgetId)
                                    setResult(Activity.RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
                                    finish()
                                }),
                            )
                        }
                    }
                }
            }
        }
    }
}
