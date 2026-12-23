package com.rm.whelk.core

/** How long a deleted item is kept, so the deletion reaches every copy before it's dropped. */
const val TOMBSTONE_DAYS = 180L

internal fun tombstoneCutoff(at: Long) = at - TOMBSTONE_DAYS * 24 * 60 * 60 * 1000

/** Changes dated later than this can't be real. */
internal fun futureLimit(at: Long) = at + 24 * 60 * 60 * 1000

/**
 * Merges two copies of the vault item by item: for each id the copy changed last wins, and a tie
 * keeps [this], unless only this copy is marked as missing its secrets. A marked copy that wins gets
 * the secrets it lacks from the other, see [filledFrom]. Deleted items older than [TOMBSTONE_DAYS]
 * are dropped. A connection was last used when either copy says it was.
 */
fun Vault.merge(incoming: Vault, at: Long = now()): Vault {
    val cutoff = tombstoneCutoff(at)
    val other = incoming.withoutFutureTimes(at, this)
    return Vault(
        connections = mergeItems(connections, other.connections, cutoff, { it.secretsKept }, { c, o -> c.filledFrom(o).copy(lastUsed = maxOf(c.lastUsed, o.lastUsed)) }),
        identities = mergeItems(identities, other.identities, cutoff, { it.secretsKept }, Identity::filledFrom),
        groups = mergeItems(groups, other.groups, cutoff),
        snippets = mergeItems(snippets, other.snippets, cutoff),
        forwards = mergeItems(forwards, other.forwards, cutoff),
        knownHosts = mergeItems(knownHosts, other.knownHosts, cutoff),
        colourSchemes = mergeItems(colourSchemes, other.colourSchemes, cutoff),
    )
}

/**
 * Deals with changes dated more than a day ahead of [at], so a file with timestamps far in the
 * future can't win over every later edit, or keep a deletion forever: a change to something
 * [mine] already has is ignored, and a new item comes in dated [at].
 */
private fun Vault.withoutFutureTimes(at: Long, mine: Vault): Vault {
    val limit = futureLimit(at)
    fun <T : Item> List<T>.fix(have: List<T>, redate: (T) -> T): List<T> {
        val ids = have.mapTo(HashSet()) { it.id }
        return mapNotNull { if (it.updated <= limit) it else if (it.id in ids) null else redate(it) }
    }
    return copy(
        connections = connections.fix(mine.connections) { it.copy(updated = at) }.map { if (it.lastUsed > limit) it.copy(lastUsed = 0) else it },
        identities = identities.fix(mine.identities) { it.copy(updated = at) },
        groups = groups.fix(mine.groups) { it.copy(updated = at) },
        snippets = snippets.fix(mine.snippets) { it.copy(updated = at) },
        forwards = forwards.fix(mine.forwards) { it.copy(updated = at) },
        knownHosts = knownHosts.fix(mine.knownHosts) { it.copy(updated = at) },
        colourSchemes = colourSchemes.fix(mine.colourSchemes) { it.copy(updated = at) },
    )
}

private fun <T : Item> mergeItems(
    mine: List<T>,
    theirs: List<T>,
    cutoff: Long,
    marked: (T) -> Boolean = { false },
    fill: (T, T) -> T = { item, _ -> item },
): List<T> {
    val out = LinkedHashMap<String, T>()
    for (item in mine) out[item.id] = item
    for (item in theirs) {
        val have = out[item.id]
        out[item.id] = when {
            have == null -> item
            item.updated > have.updated || (item.updated == have.updated && marked(have) && !marked(item)) -> fill(item, have)
            else -> fill(have, item)
        }
    }
    return out.values.filter { !(it.deleted && it.updated < cutoff) }
}

/**
 * The part of the vault shared with a team through group [groupId]: the group, its connections
 * (deleted ones too, so deletions reach the team), the jump hosts they go through, the identities
 * all of those use, and their port forwards.
 */
fun Vault.teamPart(groupId: String): Vault {
    val group = groups.filter { it.id == groupId }
    val conns = LinkedHashMap<String, Connection>()
    val queue = ArrayDeque(connections.filter { groupId in it.groupIds })
    while (queue.isNotEmpty()) {
        val c = queue.removeFirst()
        if (conns.put(c.id, c) != null) continue
        connections.firstOrNull { it.id == c.viaId }?.let { queue.addLast(it) }
    }
    val identityIds = conns.values.mapNotNull { it.identityId }.toSet()
    return Vault(
        groups = group,
        connections = conns.values.toList(),
        identities = identities.filter { it.id in identityIds },
        forwards = forwards.filter { it.connectionId in conns },
    )
}
