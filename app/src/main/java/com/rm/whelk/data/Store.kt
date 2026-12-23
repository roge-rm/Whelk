package com.rm.whelk.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.rm.whelk.core.Connection
import com.rm.whelk.core.HostKeyStore
import com.rm.whelk.core.KnownHost
import com.rm.whelk.core.Vault
import com.rm.whelk.core.VaultFile
import com.rm.whelk.core.now
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.concurrent.Executors

/** Whether the vault is open. Until it is, [Store.vault] is empty and nothing is saved. */
enum class VaultStatus { OPEN, OPENING, FAILED }

/**
 * The vault, held in memory and saved whole to vault.bin on every change, encrypted by [Secure]. Changes go through [update] on any thread; saving happens on a
 * single background thread in order. When the vault can't be opened its file is left alone and
 * changes are ignored until [retry] works.
 */
object Store {
    private const val TAG = "Store"
    private const val TOLD = "told"
    private lateinit var file: VaultFile
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private val saver = Executors.newSingleThreadExecutor { Thread(it, "VaultSaver") }
    private val listeners = mutableListOf<(Vault) -> Unit>()

    private val state = MutableStateFlow(Vault())
    val vault: StateFlow<Vault> = state

    private val openState = MutableStateFlow(VaultStatus.OPENING)
    val status: StateFlow<VaultStatus> = openState
    val isOpen get() = openState.value == VaultStatus.OPEN
    private val waiting = mutableListOf<() -> Unit>()

    private val setAsideState = MutableStateFlow(false)
    /** A vault file couldn't be read and was set aside, and the user hasn't been told. */
    val setAside: StateFlow<Boolean> = setAsideState

    fun init(context: Context) {
        file = VaultFile(File(context.filesDir, "vault.bin"), Secure)
        prefs = context.getSharedPreferences("vault", Context.MODE_PRIVATE)
        load()
    }

    /** Tries again to open a vault that wouldn't, in the background. */
    fun retry() {
        synchronized(this) {
            if (openState.value != VaultStatus.FAILED) return
            openState.value = VaultStatus.OPENING
        }
        saver.execute { load() }
    }

    /** The user gave up on a vault that won't open, so [Sync] may do the same with its file. */
    @Volatile var startedEmpty = false
        private set

    /** Sets a vault that won't open aside and starts with an empty one, in the background. */
    fun startEmpty() {
        synchronized(this) {
            if (openState.value != VaultStatus.FAILED) return
            openState.value = VaultStatus.OPENING
        }
        saver.execute {
            load {
                file.startEmpty().also {
                    startedEmpty = true
                    tellNoMore()
                }
            }
        }
    }

    /** Runs [block] now if the vault is open, or on the main thread once it is. */
    fun whenOpen(block: () -> Unit) {
        synchronized(this) {
            if (!isOpen) {
                waiting += block
                return
            }
        }
        block()
    }

    /** The user has seen that a file was set aside, so they aren't told again. */
    fun setAsideSeen() {
        tellNoMore()
        setAsideState.value = false
    }

    private fun tellNoMore() = prefs.edit().putStringSet(TOLD, file.asides().map { it.name }.toSet()).apply()

    /** Changes the vault and saves it. Does nothing while the vault isn't open. */
    fun update(change: (Vault) -> Vault) {
        val next: Vault
        synchronized(this) {
            if (!isOpen) {
                Log.w(TAG, "Change ignored, the vault isn't open")
                return
            }
            next = change(state.value)
            if (next == state.value) return
            state.value = next
        }
        saver.execute { save(next) }
        listeners.toList().forEach { it(next) }
    }

    /** Called after each change, for sync. */
    fun addListener(l: (Vault) -> Unit) {
        listeners += l
    }

    /** Marks the connection used now. [connection] may be from before a sync, so only its id counts. */
    fun touch(connection: Connection) = update { it.used(connection.id, now()) }

    val hostKeys = object : HostKeyStore {
        override fun get(host: String, port: Int): KnownHost? = state.value.knownHost(host, port)
        override fun put(host: String, port: Int, keyType: String, key: String) =
            update { it.put(KnownHost(KnownHost.idFor(host, port), keyType, key)) }
    }

    private fun load(open: () -> Vault = { file.open(Sync::recovered) }) {
        val opened = try {
            open()
        } catch (e: Exception) {
            Log.e(TAG, "Can't open the vault", e)
            openState.value = VaultStatus.FAILED
            return
        }
        val told = prefs.getStringSet(TOLD, emptySet()).orEmpty()
        setAsideState.value = file.asides().any { it.name !in told }
        val blocks = synchronized(this) {
            state.value = opened
            openState.value = VaultStatus.OPEN
            waiting.toList().also { waiting.clear() }
        }
        if (blocks.isNotEmpty()) main.post { blocks.forEach { it() } }
    }

    private fun save(vault: Vault) {
        try {
            file.save(vault)
        } catch (e: Exception) {
            Log.e(TAG, "Can't save the vault", e)
        }
    }
}
