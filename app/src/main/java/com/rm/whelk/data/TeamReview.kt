package com.rm.whelk.data

import android.content.Context
import android.content.SharedPreferences
import com.rm.whelk.core.CancelledException
import com.rm.whelk.core.Connection
import com.rm.whelk.core.TeamChange
import com.rm.whelk.core.Vault
import com.rm.whelk.core.describeTeamChanges
import com.rm.whelk.core.teamChanges
import com.rm.whelk.session.Ask
import com.rm.whelk.session.Prompts

/**
 * Connections a team file changed in a way that could send your saved login somewhere new or run
 * something. Each asks once before it next connects. Kept on this phone only.
 */
object TeamReview {
    /** Entries are "connection id|change". Ones from before changes were kept are just the id. */
    private const val KEY = "ids"
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        prefs = context.getSharedPreferences("team-review", Context.MODE_PRIVATE)
    }

    private fun entries(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty()

    private fun change(entry: String): Pair<String, TeamChange> {
        val change = TeamChange.entries.firstOrNull { it.name == entry.substringAfterLast('|', "") }
        return if (change == null) entry to TeamChange.WHERE else entry.substringBeforeLast('|') to change
    }

    /** Notes what a team merge changed. Saved before it returns, as the merged vault is saved after. */
    fun noteChanges(before: Vault, after: Vault) {
        val changed = teamChanges(before, after).flatMap { (id, changes) -> changes.map { "$id|${it.name}" } }
        if (changed.isNotEmpty()) synchronized(this) { prefs.edit().putStringSet(KEY, entries() + changed).commit() }
    }

    /**
     * Asks before using [connection] if a team file changed it or any jump host on the way.
     * Blocks; throws if the user says no.
     */
    fun confirm(promptId: Int, connection: Connection, vault: Vault) {
        var c: Connection? = connection
        val seen = HashSet<String>()
        while (c != null && seen.add(c.id)) {
            confirmOne(promptId, c, vault)
            c = vault.connection(c.viaId)
        }
    }

    private fun confirmOne(promptId: Int, connection: Connection, vault: Vault) {
        val noted = entries().filter { change(it).first == connection.id }.toSet()
        if (noted.isEmpty()) return
        val text = describeTeamChanges(noted.map { change(it).second }.toSet(), connection, vault)
        val ok = Prompts.ask(
            Ask.Confirm(promptId, "Changed by your team", "${connection.title(vault)}\n$text", "Connect", "Cancel"),
        ) == "yes"
        if (!ok) throw CancelledException()
        // The answer only counts for what was shown. A team may have changed it again meanwhile, and a
        // session reconnecting has the connection as it was when it opened.
        synchronized(this) {
            val current = Store.vault.value
            if (current.connection(connection.id)?.undated() != connection.undated()) return
            if (connection.id in teamChanges(vault, current)) return
            prefs.edit().putStringSet(KEY, entries() - noted).apply()
        }
    }

    private fun Connection.undated() = copy(lastUsed = 0, updated = 0)
}
