package com.rm.whelk.core

/**
 * The vault with passwords, private keys and passphrases left out, for backups and sync files when
 * secrets stay on the phone. Items that had one are marked, so [withSecretsFrom] knows to put back
 * the copy's own secrets instead of taking the empty ones as removed.
 */
fun Vault.withoutSecrets(): Vault = copy(
    identities = identities.map { i ->
        if (i.password == null && i.privateKey == null && i.passphrase == null) i
        else i.copy(password = null, privateKey = null, passphrase = null, secretsKept = true)
    },
    connections = connections.map { c ->
        if (c.proxy.password.isEmpty()) c
        else c.copy(proxy = c.proxy.copy(password = ""), secretsKept = true)
    },
)

/** Every secret of an identity, null for the ones it doesn't have. */
internal fun Identity.secrets() = listOf(password, privateKey, passphrase)

/**
 * This identity with the secrets it lacks from [other], an older or equal copy, if it's marked as
 * missing them. It stays marked, as [other]'s may be out of date, so a full copy from the same time
 * still wins over it later. Only when [other] is that copy is the mark dropped.
 */
internal fun Identity.filledFrom(other: Identity): Identity = when {
    !secretsKept || deleted -> this
    !other.secretsKept && other.updated == updated ->
        copy(password = other.password, privateKey = other.privateKey, passphrase = other.passphrase, secretsKept = false)
    else -> copy(
        password = password ?: other.password,
        privateKey = privateKey ?: other.privateKey,
        passphrase = passphrase ?: other.passphrase,
    )
}

/** The same for a connection's proxy password. */
internal fun Connection.filledFrom(other: Connection): Connection = when {
    !secretsKept || deleted -> this
    !other.secretsKept && other.updated == updated -> copy(proxy = proxy.copy(password = other.proxy.password), secretsKept = false)
    else -> copy(proxy = proxy.copy(password = proxy.password.ifEmpty { other.proxy.password }))
}

/** How good a copy's secrets are. Between copies from the same time the higher one is kept in a file. */
internal fun Identity.secretsRank() = if (secretsKept) secrets().count { it != null } else 10
internal fun Connection.secretsRank() = if (secretsKept) (if (proxy.password.isEmpty()) 0 else 1) else 10

/**
 * This identity as the user saved it over [original]. Changing or removing a secret here counts for
 * every copy, unless some are still missing here.
 */
fun Identity.savedOver(original: Identity): Identity {
    val missing = original.secrets().all { it == null } || (publicKey != null && privateKey == null && hardwareKey == null)
    return if (!original.secretsKept || missing || secrets() == original.secrets()) this else copy(secretsKept = false)
}

/** The same for a connection's proxy password. */
fun Connection.savedOver(original: Connection): Connection =
    if (!original.secretsKept || original.proxy.password.isEmpty() || proxy.password == original.proxy.password) this else copy(secretsKept = false)

/** Puts back secrets from [local] on items that came from a copy without them, matched by id. See [filledFrom]. */
fun Vault.withSecretsFrom(local: Vault): Vault {
    val ids = local.identities.associateBy { it.id }
    val conns = local.connections.associateBy { it.id }
    return copy(
        identities = identities.map { i -> ids[i.id]?.let { i.filledFrom(it) } ?: i },
        connections = connections.map { c -> conns[c.id]?.let { c.filledFrom(it) } ?: c },
    )
}

/**
 * Merges in [old], this phone's own vault from before it couldn't be read. Secrets come back from
 * it for items marked as missing them, and for ones that lost them but haven't changed since.
 */
fun Vault.recover(old: Vault, at: Long = now()): Vault {
    val ids = old.identities.associateBy { it.id }
    val conns = old.connections.associateBy { it.id }
    return copy(
        identities = identities.map { i ->
            if (i.updated == ids[i.id]?.updated && i.secrets().all { it == null }) i.copy(secretsKept = true) else i
        },
        connections = connections.map { c ->
            if (c.updated == conns[c.id]?.updated && c.proxy.password.isEmpty()) c.copy(secretsKept = true) else c
        },
    ).merge(old, at)
}

/**
 * What to write to the user's own sync file, given what's in [file] now. With [keepSecrets] it all
 * goes without secrets. Otherwise a copy from the same time is only replaced by one with better
 * secrets, so two phones don't keep rewriting each other's. Marked ones in [apart], see
 * [TeamLinks.keptApart], go with the secrets the file has, as this phone's may be out of date.
 */
fun Vault.ownFile(file: Vault, keepSecrets: Boolean, apart: Set<String> = emptySet()): Vault {
    val bare = withoutSecrets()
    if (keepSecrets) return bare
    fun <T : Item> List<T>.doubted(stripped: List<T>, theirs: List<T>, marked: (T) -> Boolean, fill: (T, T) -> T) = zip(stripped) { a, s ->
        if (a.key !in apart || !marked(a)) a else theirs.firstOrNull { it.id == a.id }?.let { fill(s, it) } ?: s
    }
    fun <T : Item> pick(mine: List<T>, theirs: List<T>, rank: (T) -> Int = { 0 }): List<T> {
        val there = theirs.associateBy { it.id }
        return mine.map { o -> there[o.id]?.takeIf { it.updated == o.updated && rank(it) >= rank(o) } ?: o }
    }
    return Vault(
        // This phone's is the latest use of both once they're merged.
        connections = pick(connections.doubted(bare.connections, file.connections, { it.secretsKept }, Connection::filledFrom), file.connections) { it.secretsRank() }.zip(connections) { c, o -> c.copy(lastUsed = o.lastUsed) },
        identities = pick(identities.doubted(bare.identities, file.identities, { it.secretsKept }, Identity::filledFrom), file.identities) { it.secretsRank() },
        groups = pick(groups, file.groups),
        snippets = pick(snippets, file.snippets),
        forwards = pick(forwards, file.forwards),
        knownHosts = pick(knownHosts, file.knownHosts),
        colourSchemes = pick(colourSchemes, file.colourSchemes),
    )
}
