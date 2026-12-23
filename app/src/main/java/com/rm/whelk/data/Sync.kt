package com.rm.whelk.data

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.rm.whelk.core.DamagedFileException
import com.rm.whelk.core.KeptFile
import com.rm.whelk.core.KeyGoneException
import com.rm.whelk.core.Connection
import com.rm.whelk.core.Sealed
import com.rm.whelk.core.TeamLinks
import com.rm.whelk.core.TeamStart
import com.rm.whelk.core.Vault
import com.rm.whelk.core.merge
import com.rm.whelk.core.mergeTeam
import com.rm.whelk.core.newId
import com.rm.whelk.core.now
import com.rm.whelk.core.ownFile
import com.rm.whelk.core.refusingTogether
import com.rm.whelk.core.seedTeam
import com.rm.whelk.core.teamFile
import com.rm.whelk.core.teamPart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * A sync file in a folder the user picked: the whole vault, or for a team, one group and what it
 * uses. Kept on this device only, in sync.bin.
 */
@Serializable
data class SyncTarget(
    val id: String = newId(),
    /** A tree URI from the system folder picker. */
    val folder: String,
    val folderName: String = "",
    val file: String,
    val passphrase: String,
    val team: Boolean = false,
    /** The shared group, for a team. Null until a joined team file is first read. */
    val groupId: String? = null,
    /** What came from this team's file, for a team. */
    val links: TeamLinks = TeamLinks(),
    val lastSync: Long = 0,
    val lastError: String? = null,
    /** A team the user stopped syncing, kept only for its [links]. */
    val removed: Boolean = false,
)

/**
 * Two way sync through encrypted files. Each round reads the file (and any conflicted copies a
 * sync app left beside it), merges them into the vault, then writes the merged result back if it
 * differs. Runs on one background thread, a few seconds after each change and when the app opens.
 */
object Sync {
    private const val TAG = "Sync"
    private const val DELAY_MS = 5_000L
    private lateinit var appContext: Context
    private lateinit var file: KeptFile<List<SyncTarget>>
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Sync") }
    private val main = Handler(Looper.getMainLooper())
    private val serializer = ListSerializer(SyncTarget.serializer())

    /** All of them, with the teams that were removed. */
    @Volatile private var all: List<SyncTarget> = emptyList()
    private val state = MutableStateFlow<List<SyncTarget>>(emptyList())
    val targets: StateFlow<List<SyncTarget>> = state
    val running = MutableStateFlow(false)

    /** Whether sync.bin has been read. Until then it isn't written, and changes wait in [unsaved]. */
    @Volatile private var loaded = false
    private val unsaved = mutableListOf<(List<SyncTarget>) -> List<SyncTarget>>()

    private val later = Runnable { syncAll() }

    /** Goes before [Store.init], which may call [recovered]. */
    fun prepare(context: Context) {
        appContext = context.applicationContext
        file = KeptFile(File(appContext.filesDir, "sync.bin"), Secure) { Vault.json.decodeFromString(serializer, it) }
    }

    fun init() {
        Store.addListener { schedule() }
        Store.whenOpen {
            load(retry = true)
            schedule()
        }
    }

    /** Reads sync.bin if it hasn't been yet. An error that may pass leaves it for the next try. */
    @Synchronized
    private fun load(retry: Boolean) {
        if (loaded) return
        try {
            val saved = try {
                file.read(retry).orEmpty()
            } catch (e: DamagedFileException) {
                Log.e(TAG, "Sync settings are damaged")
                file.setAside()
                emptyList()
            } catch (e: KeyGoneException) {
                Log.e(TAG, "The key for the sync settings is gone")
                file.setAside()
                emptyList()
            } catch (e: Exception) {
                if (!Store.startedEmpty) throw e
                Log.e(TAG, "Can't read sync settings, starting empty", e)
                file.setAside()
                emptyList()
            }
            put(unsaved.fold(saved) { list, f -> f(list) })
            loaded = true
        } catch (e: Exception) {
            Log.e(TAG, "Can't read sync settings", e)
            return
        }
        if (unsaved.isNotEmpty()) save()
        unsaved.clear()
    }

    private fun put(list: List<SyncTarget>) {
        all = list
        state.value = list.filter { !it.removed }
    }

    private fun save() {
        try {
            file.write(Vault.json.encodeToString(serializer, all))
        } catch (e: Exception) {
            Log.e(TAG, "Can't save sync settings", e)
        }
    }

    /** Syncs a few seconds from now, so a run of changes goes out together. */
    fun schedule() {
        if (!Store.isOpen || (loaded && state.value.isEmpty())) return
        main.removeCallbacks(later)
        main.postDelayed(later, DELAY_MS)
    }

    fun syncAll() {
        main.removeCallbacks(later)
        // An empty vault that only failed to open must not go out to the sync files.
        if (!Store.isOpen) return
        worker.execute {
            load(retry = true)
            running.value = true
            try {
                // Teams first, so what a team shares is seen coming from its own file.
                for (t in state.value.sortedBy { !it.team }) syncOne(t)
            } finally {
                running.value = false
            }
        }
    }

    fun add(t: SyncTarget) {
        change { it + t }
        syncAll()
    }

    /** Stops syncing. A team's links are kept, for when its group is shared or joined again. */
    fun remove(id: String) = change { list ->
        val gone = list.firstOrNull { it.id == id }
        val rest = list.filter { it.id != id }
        val earlier = list.any { it.removed && it.groupId == gone?.groupId }
        // One that never synced has no links to keep.
        if (gone == null || !gone.team || gone.groupId == null || (earlier && !gone.links.seeded)) rest
        else rest.filter { !(it.removed && it.groupId == gone.groupId) } +
            gone.copy(removed = true, folder = "", folderName = "", file = "", passphrase = "", lastError = null)
    }

    private fun change(f: (List<SyncTarget>) -> List<SyncTarget>) {
        synchronized(this) {
            put(f(all))
            if (loaded) save() else unsaved += f
        }
    }

    private fun record(id: String, f: (SyncTarget) -> SyncTarget) = change { list -> list.map { if (it.id == id) f(it) else it } }

    private fun syncOne(t: SyncTarget) {
        try {
            val dir = DocumentFile.fromTreeUri(appContext, Uri.parse(t.folder))
                ?: throw IllegalStateException("Can't open the folder")
            if (!dir.canWrite()) throw IllegalStateException("No access to the folder. Pick it again.")
            val stem = t.file.substringBeforeLast('.')
            val files = dir.listFiles().filter { f ->
                val n = f.name ?: return@filter false
                n == t.file || (n.startsWith(stem) && n.contains("conflict", ignoreCase = true))
            }
            val main = files.firstOrNull { it.name == t.file }
            val conflicts = files.filter { it.name != t.file }

            var remote: Vault? = null
            val unreadable = HashSet<String>()
            for (f in files.sortedBy { it != main }) {
                try {
                    val bytes = appContext.contentResolver.openInputStream(f.uri)!!.use { it.readBytes() }
                    val read = Vault.fromJson(Sealed.open(bytes, t.passphrase.toCharArray()).toString(Charsets.UTF_8))
                    // The first is kept as it is, as merging would redate changes from the future.
                    remote = remote?.merge(read) ?: read
                } catch (e: Exception) {
                    // A conflict copy that won't open is left alone; only the main file has to read.
                    if (f == main) throw e
                    f.name?.let { unreadable += it }
                }
            }

            val file = remote ?: Vault()
            val out = if (t.team) {
                val groupId = t.groupId ?: file.groups.firstOrNull { !it.deleted }?.id ?: throw IllegalStateException("No shared group in that file")
                val incoming = file.teamPart(groupId)
                mergeTeam(t.id, groupId, incoming)
                // The vault first: links that came from a file are saved before the vault that has them.
                val vault = Store.vault.value
                val links = state.value.firstOrNull { it.id == t.id }?.links ?: return
                vault.teamFile(groupId, incoming, links, keepSecrets = Settings.value.secretsStayHere)
            } else {
                mergeOther { it.merge(file) }
                val apart = state.value.filter { it.team }.flatMap { it.links.keptApart() }.toSet()
                Store.vault.value.ownFile(file, keepSecrets = Settings.value.secretsStayHere, apart)
            }
            if (main == null || conflicts.isNotEmpty() || out.normal() != file.normal()) {
                val sealed = Sealed.seal(out.toJson().toByteArray(Charsets.UTF_8), t.passphrase.toCharArray())
                val target = main ?: dir.createFile("application/octet-stream", t.file)
                    ?: throw IllegalStateException("Can't make ${t.file}")
                appContext.contentResolver.openOutputStream(target.uri, "wt")!!.use { it.write(sealed) }
                // The conflicted copies are merged in now.
                for (c in conflicts) if (c.name !in unreadable) runCatching { c.delete() }
            }
            record(t.id) { it.copy(lastSync = now(), lastError = null) }
        } catch (e: Exception) {
            // Parse errors quote the decrypted text, so only their kind is logged and shown.
            val parse = e is kotlinx.serialization.SerializationException || e is IllegalArgumentException
            if (parse) Log.w(TAG, "Sync failed: ${e.javaClass.simpleName}") else Log.w(TAG, "Sync failed", e)
            val message = when (e) {
                is Sealed.WrongPassphrase -> "Wrong passphrase, or the file is damaged"
                is SecurityException -> "No access to the folder. Pick it again."
                else -> if (parse) "The sync file couldn't be read" else e.message ?: e.javaClass.simpleName
            }
            record(t.id) { it.copy(lastError = message) }
        }
    }

    /** Merges a team's part of its file into the vault, see [com.rm.whelk.core.mergeTeam]. */
    private fun mergeTeam(id: String, groupId: String, incoming: Vault) {
        val merged = merging { before ->
            val target = state.value.firstOrNull { it.id == id } ?: return
            val elsewhere = all.filter { it.team && it.id != id }.flatMap { it.links.refusedFromFile() }.toSet()
            // The same group from before it was removed.
            val earlier = if (target.links.seeded) null else all.firstOrNull { it.removed && it.groupId == groupId }
            val start = earlier?.links?.copy(seeded = false) ?: target.links
            val links = before.seedTeam(groupId, incoming, start, target.start(), elsewhere)
            val merge = before.mergeTeam(groupId, incoming, links)
            TeamReview.noteChanges(before, merge.vault)
            saveTargets(without = earlier?.id) { t ->
                if (t.id == id) t.copy(groupId = groupId, links = merge.links)
                else t.afterOtherMerge(before, merge.vault)
            }
            merge.vault
        } ?: return
        // Again, in case it connected as it was between the first note and the merge.
        TeamReview.noteChanges(merged.first, merged.second)
    }

    /** Changes the vault from a file that isn't a team's, a backup or this user's own sync file. Throws if it can't. */
    fun mergeOther(change: (Vault) -> Vault) {
        merging { before ->
            change(before).also { after -> saveTargets { it.afterOtherMerge(before, after) } }
        }
    }

    /** Called while the vault opens, after one from before was merged in and before that's saved. Throws if it can't save. */
    fun recovered(before: Vault, after: Vault) = saveTargets { t ->
        if (!t.team || t.groupId == null) t else t.copy(links = t.links.afterRecovery(before, after, t.groupId))
    }

    /** Adds [copy], made from [original]. What a team's file linked on one isn't the user's on the other either. Throws if it can't. */
    fun duplicate(original: Connection, copy: Connection) {
        merging { before ->
            saveTargets { if (it.team) it.copy(links = it.links.copied(original.id, copy.id)) else it }
            before.put(copy)
        }
    }

    private fun SyncTarget.start() = when {
        groupId == null -> TeamStart.JOINED
        lastSync == 0L -> TeamStart.SHARED
        else -> TeamStart.UPDATED
    }

    private fun SyncTarget.afterOtherMerge(before: Vault, after: Vault): SyncTarget =
        if (!team || groupId == null) this else copy(links = links.afterOtherMerge(before, after, groupId))

    private val mergeLock = Any()

    /**
     * Runs [change] on the vault and puts the result in its place, again if the user changed
     * something meanwhile. Returns the vault before and after, or null if it isn't open.
     */
    private inline fun merging(change: (Vault) -> Vault): Pair<Vault, Vault>? = synchronized(mergeLock) {
        repeat(10) {
            if (!Store.isOpen) return null
            val before = Store.vault.value
            val after = change(before)
            var done = false
            Store.update { if (it === before) after.also { done = true } else it }
            if (done) return before to after
        }
        throw IllegalStateException("The vault kept changing")
    }

    /** Changes the targets and saves them, or throws and changes nothing. */
    @Synchronized
    private fun saveTargets(without: String? = null, change: (SyncTarget) -> SyncTarget) {
        load(retry = false)
        if (!loaded) throw IOException("Can't read the sync settings")
        val changed = all.filter { it.id != without }.map(change)
        val teams = changed.filter { it.team && it.groupId != null }
        val links = teams.map { it.id }.zip(teams.map { it.links }.refusingTogether()).toMap()
        val next = changed.map { t -> links[t.id]?.let { t.copy(links = it) } ?: t }
        if (next == all) return
        file.write(Vault.json.encodeToString(serializer, next))
        put(next)
    }

    /** The vault with every list in id order, to compare two copies. */
    private fun Vault.normal() = Vault(
        connections = connections.sortedBy { it.id },
        identities = identities.sortedBy { it.id },
        groups = groups.sortedBy { it.id },
        snippets = snippets.sortedBy { it.id },
        forwards = forwards.sortedBy { it.id },
        knownHosts = knownHosts.sortedBy { it.id },
        colourSchemes = colourSchemes.sortedBy { it.id },
    )
}
