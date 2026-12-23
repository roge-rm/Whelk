package com.rm.whelk.core

import kotlinx.serialization.Serializable

/**
 * One item leading to another within a team's group: the group to a connection when [from] is null,
 * a connection to its jump host with [via], otherwise a connection to its identity.
 */
@Serializable
data class TeamLink(val from: String?, val to: String, val via: Boolean = false) {
    /** The [Item.key] of what it leads to. */
    internal val key get() = if (from == null || via) connectionKey(to) else identityKey(to)
}

// A file can give a connection and an identity the same id, so anything kept for both is kept by these.
internal fun connectionKey(id: String) = "c:$id"
internal fun identityKey(id: String) = "i:$id"

internal val Item.key: String? get() = when (this) {
    is Connection -> connectionKey(id)
    is Identity -> identityKey(id)
    else -> null
}

/**
 * What a phone remembers about a team between syncs. Anyone with the team's passphrase can write
 * its file, so a link that came from a file never shares the user's own items, only ones [born] in
 * the team. Links not listed were made by the user in the app.
 */
@Serializable
data class TeamLinks(
    /** Whether the links from before this was kept have been looked at, see [seedTeam]. */
    val seeded: Boolean = false,
    /** Links that came from a file, kept for as long as they last. */
    val fromFile: Set<TeamLink> = emptySet(),
    /**
     * Links that share nothing until the team's file has the same secrets: ones that were here when
     * the phone joined, and ones whose secrets changed elsewhere, see [afterOtherMerge].
     */
    val held: Set<TeamLink> = emptySet(),
    /** Links that share what they lead to, but without its secrets. */
    val bare: Set<TeamLink> = emptySet(),
    /** Links that share what they lead to both ways, but whose secrets stay as they are on each side. */
    val apart: Set<TeamLink> = emptySet(),
    /**
     * Links from before this was kept that share in full, though it isn't known who made them. See
     * [afterOtherMerge].
     */
    val early: Set<TeamLink> = emptySet(),
    /**
     * [Item.key]s of what's shared without secrets that the file had a newer copy of at the start, with its time, so
     * an old one isn't sent over it. It ends when this phone gets that copy or a later one.
     */
    val behind: Map<String, Long> = emptyMap(),
    /** [Item.key]s of connections and identities that first came here from the team's file. */
    val born: Set<String> = emptySet(),
    /** Keys that were in [born] until other secrets came for them from elsewhere, see [afterOtherMerge]. */
    val unborn: Set<String> = emptySet(),
    /** [Item.key]s of the user's own items the file has a copy of that was turned away at the last sync. */
    val turnedAway: Set<String> = emptySet(),
) {
    internal fun share(link: TeamLink): Share = when {
        link in held || refuses(link) -> Share.NONE
        link in bare -> Share.BARE
        // Until that's settled, another link to it doesn't open it either.
        !link.via && apart.any { it.key == link.key } -> Share.APART
        else -> Share.FULL
    }

    private fun refuses(link: TeamLink) = link in fromFile && link.key !in born

    /** Drops links and ids that [vault] no longer has. One that lost the group altogether says nothing. */
    private fun pruned(vault: Vault, links: Set<TeamLink>, groupId: String): TeamLinks {
        if (vault.groups.none { it.id == groupId }) return this
        val keys = vault.times().keys
        // Taking a connection out of the group lets go of what it was held back with.
        val led = HashSet<TeamLink>()
        vault.reach(groupId) { led += it; Share.FULL }
        return copy(
            fromFile = fromFile intersect links, held = held intersect led, bare = bare intersect links,
            apart = apart intersect links, early = early intersect links,
            behind = behind.filterKeys { it in keys }, born = born intersect keys, unborn = unborn intersect keys,
        )
    }

    /**
     * After merging the team's file, with [added] the keys of what was new here. Every new link is
     * noted, whether or not the group leads to it, as a later sync may make it do so.
     */
    internal fun afterTeamMerge(before: Vault, after: Vault, groupId: String, added: Set<String>): TeamLinks {
        val old = before.links(groupId)
        val kept = pruned(before, old, groupId)
        return kept.copy(fromFile = kept.fromFile + (after.links(groupId) - old), born = kept.born + added)
    }

    /**
     * After a merge from [before] to [after] from somewhere other than this team's file: another
     * sync file or a backup. New links are noted when the group leads to them, or when their
     * connection was born in the team or put in the group by a file, as the group may lead there
     * later. The rest are between the user's own items.
     *
     * Something born in the team that gets other secrets this way may be the user's own under an id
     * the team also used, so it counts as the user's until the team's file has the same ones. What an [early] link leads to and gets other
     * secrets this way counts as the user's until then too.
     */
    fun afterOtherMerge(before: Vault, after: Vault, groupId: String): TeamLinks {
        val secrets = before.secrets()
        val different = after.secrets().filter { (key, s) -> s != secrets[key] && s.some() }.keys
        val changed = different intersect born
        val old = before.links(groupId)
        val was = before.reach(groupId, ::share)
        val kept = pruned(before, old, groupId).let {
            // Behind a jump host its secrets don't go out anyway.
            val (bare, held) = old.filter { l -> l.key in changed }.partition { l -> was.isBare(l.key) }
            it.copy(bare = it.bare + bare, held = it.held + held, born = it.born - changed, unborn = it.unborn + changed)
        }
        val new = after.links(groupId) - old
        val grouped = (kept.fromFile + new).filter { it.from == null }.mapTo(HashSet()) { it.to }
        var next = kept.copy(fromFile = kept.fromFile + new.filter { it.from != null && (connectionKey(it.from) in born || it.from in grouped) })
        after.reach(groupId) { link ->
            if (link in new) next = next.copy(fromFile = next.fromFile + link)
            next.share(link)
        }
        val now = after.reach(groupId, next::share)
        for (link in next.early) if (link.key in different && next.share(link) == Share.FULL) {
            next = if (now.isBare(link.key)) next.copy(bare = next.bare + link) else next.copy(held = next.held + link)
        }
        val had = before.times()
        val has = after.times()
        next = next.copy(behind = next.behind.filter { (key, at) -> has[key]?.let { it == had[key] || it < at } ?: false })
        return next.guarded(was, before, after, null, groupId)
    }

    /** With the secrets [link] leads to kept here. A login used outside the group too is likely the user's own, so it only goes out. */
    internal fun doubting(link: TeamLink, vault: Vault, groupId: String): TeamLinks {
        val own = link.from != null && !link.via && vault.connections.any { !it.deleted && groupId !in it.groupIds && it.identityId == link.to }
        return if (own) copy(bare = bare + link, early = early - link) else copy(apart = apart + link, early = early - link)
    }

    /**
     * With the secrets kept here of what's shared in full now but wasn't in [was], when a file did
     * that and [file] doesn't have the same ones.
     */
    internal fun guarded(was: Reach, before: Vault, after: Vault, file: Vault?, groupId: String): TeamLinks {
        val had = before.secrets().keys
        val mine = after.secrets()
        val theirs = file?.secrets().orEmpty()
        val now = after.reach(groupId, ::share)
        val links = after.links(groupId)
        val risen = mine.filter { (key, secrets) ->
            now.share(key) == Share.FULL && was.share(key) != Share.FULL && key in had &&
                if (secrets.some()) secrets != theirs[key] else key.startsWith(identityKey("")) && key !in born && early.none { it.key == key }
        }.keys
        val open = links.filter { share(it) == Share.FULL && !it.via && it.key in risen }
        return copy(bare = bare + open)
    }

    /**
     * After this phone's own vault from before it couldn't be read was merged in. If the group was
     * gone meanwhile, what's remembered here is still about that vault.
     */
    fun afterRecovery(before: Vault, after: Vault, groupId: String): TeamLinks =
        if (before.groups.none { it.id == groupId }) this else afterOtherMerge(before, after, groupId)

    /**
     * Opens up what has the same secrets in the team's file as here, as the team has them already.
     * What was [born] in the team before is again. What was [held] and is in the file now is shared
     * if it's a connection with no secrets here.
     */
    internal fun reborn(mine: Vault, file: Vault, groupId: String): TeamLinks {
        val ours = mine.secrets()
        val theirs = file.secrets()
        val same = ours.filter { (id, s) -> s.some() && s == theirs[id] }.keys
        val back = same intersect unborn
        val inFile = file.links(groupId)
        fun Set<TeamLink>.matched() = filterTo(HashSet()) { it in inFile && it.key in same }
        val open = bare.matched() + apart.matched() + held.matched()
        val found = held.filter { it in inFile && it.key in theirs && !ours[it.key].orEmpty().some() && (it.from == null || it.via) }
        val opened = back + open.map { it.key }
        return copy(
            born = born + back,
            unborn = unborn - back,
            turnedAway = turnedAway - opened,
            bare = bare.filterTo(HashSet()) { it !in open && it.key !in back },
            apart = apart - open + found.filter { it.from == null },
            held = held.filterTo(HashSet()) { it !in open && it !in found && it.key !in back },
            early = early - open,
            behind = behind.filterKeys { mine.differs(it, file) },
        )
    }

    /** [Item.key]s of what's shared with each side keeping its own secrets, for [ownFile]. */
    fun keptApart(): Set<String> = apart.mapTo(HashSet()) { it.key }

    /** The links to the user's own items that a file made, for this phone's other teams to refuse too. */
    fun refusedFromFile(): Set<TeamLink> = fromFile.filterTo(HashSet()) { it.from != null && refuses(it) }

    /** Gives connection [to], a copy of [from] the user made, the same links. */
    fun copied(from: String, to: String): TeamLinks {
        // One born in the team shares its copy too, but the copy itself isn't born there.
        val group = TeamLink(null, from)
        fun Set<TeamLink>.more() = this + mapNotNull {
            if (it.from == from) it.copy(from = to) else if (it == group && share(it) != Share.FULL) it.copy(to = to) else null
        }
        return copy(fromFile = fromFile.more(), held = held.more(), bare = bare.more(), apart = apart.more(), early = early.more())
    }
}

/** Has each of one phone's teams refuse what the others' files linked, as a connection can be in several groups. */
fun List<TeamLinks>.refusingTogether(): List<TeamLinks> {
    val all = flatMapTo(HashSet()) { it.refusedFromFile() }
    return map { it.copy(fromFile = it.fromFile + all) }
}

/** How much of an item a team gets. In order, least first. With [APART] each side keeps its own secrets. */
internal enum class Share { NONE, BARE, APART, FULL }

private fun List<String?>.some() = any { !it.isNullOrEmpty() }

/** Whether [file] has another version of the item with [key], apart from its secrets. */
private fun Vault.differs(key: String?, file: Vault): Boolean {
    fun Item.plain() = when (this) {
        is Connection -> copy(proxy = proxy.copy(password = ""), secretsKept = false, lastUsed = 0, updated = 0)
        is Identity -> copy(password = null, privateKey = null, passphrase = null, offerToAll = false, secretsKept = false, updated = 0)
        else -> this
    }
    val theirs = (file.connections + file.identities).firstOrNull { it.key == key } ?: return false
    return (connections + identities).any { it.key == key && it.plain() != theirs.plain() }
}

/** The secrets of each connection and identity, by [Item.key]. */
private fun Vault.secrets(): Map<String, List<String?>> =
    connections.associate { connectionKey(it.id) to listOf<String?>(it.proxy.password) } + identities.associate { identityKey(it.id) to it.secrets() }

private fun Vault.times(): Map<String, Long> =
    connections.associate { connectionKey(it.id) to it.updated } + identities.associate { identityKey(it.id) to it.updated }

private fun Vault.links(groupId: String): Set<TeamLink> = connections.flatMapTo(HashSet()) { c ->
    listOfNotNull(
        if (groupId in c.groupIds) TeamLink(null, c.id) else null,
        c.identityId?.let { TeamLink(c.id, it) },
        c.viaId?.let { TeamLink(c.id, it, via = true) },
    )
}

internal class Reach(val connections: Map<String, Share>, val identities: Map<String, Share>) {
    private val byKey = connections.mapKeys { connectionKey(it.key) } + identities.mapKeys { identityKey(it.key) }
    fun share(key: String?) = byKey[key]
    fun isBare(key: String?) = share(key) == Share.BARE
}

/**
 * What the team's group leads to, following each link as far as [share] lets it. A jump host that
 * isn't in the group itself comes without secrets, and so does its identity.
 */
internal fun Vault.reach(groupId: String, share: (TeamLink) -> Share): Reach {
    val byId = connections.associateBy { it.id }
    val conns = LinkedHashMap<String, Share>()
    val ids = HashMap<String, Share>()
    val queue = ArrayDeque<String>()
    fun visit(id: String, s: Share) {
        if (id !in byId || s <= (conns[id] ?: Share.NONE)) return
        conns[id] = s
        queue.addLast(id)
    }
    for (c in connections) if (groupId in c.groupIds) visit(c.id, share(TeamLink(null, c.id)))
    while (queue.isNotEmpty()) {
        val c = byId.getValue(queue.removeFirst())
        val s = conns.getValue(c.id)
        c.viaId?.let { visit(it, minOf(Share.BARE, share(TeamLink(c.id, it, via = true)))) }
        c.identityId?.let {
            // One whose own secrets stay here doesn't hold back its login.
            val i = minOf(if (s == Share.APART) Share.FULL else s, share(TeamLink(c.id, it)))
            if (i > (ids[it] ?: Share.NONE)) ids[it] = i
        }
    }
    return Reach(conns, ids)
}

/** How a phone comes to a team's first sync: its user shared the group, joined, or updated from 0.6.4 with the team set up. */
enum class TeamStart { SHARED, JOINED, UPDATED }

/**
 * Sorts out the links that were here before [TeamLinks] was kept, on a team's first sync with it.
 * [incoming] is the team's part of the file. The table in docs/SECURITY-FIXES.md has every case.
 *
 * Links in a group the user just shared are the user's, and what's only here on a phone that joined
 * or has other secrets in the file is held back. Otherwise it isn't known who made a link, so secrets only keep going out if the
 * file has the same ones or there are none here. Links the group doesn't lead to are left alone.
 * Ones whose item isn't here yet are [TeamLinks.early].
 * [elsewhere] is what other teams have in [TeamLinks.refusedFromFile].
 */
fun Vault.seedTeam(groupId: String, incoming: Vault, links: TeamLinks, start: TeamStart, elsewhere: Set<TeamLink> = emptySet()): TeamLinks {
    if (links.seeded) return links
    val inFile = incoming.links(groupId)
    val ours = secrets()
    val theirs = incoming.secrets()
    var next = links.copy(seeded = true, fromFile = links.fromFile + elsewhere)
    val most = reach(groupId) { Share.FULL }
    // Follows every link, as one that's held back now may be let through later.
    reach(groupId) { link ->
        val both = link in inFile && link.key in theirs
        if (next.share(link) == Share.FULL && link.key !in next.born) when {
            // Its item may still come from elsewhere, as the user's own.
            link.key !in ours -> if (start != TeamStart.SHARED || link in inFile) next = next.copy(early = next.early + link)
            start == TeamStart.JOINED && !both -> next = next.copy(held = next.held + link)
            start == TeamStart.SHARED && link !in inFile -> {}
            link.via -> {}
            !ours.getValue(link.key).some() || ours[link.key] == theirs[link.key] -> next = next.copy(early = next.early + link)
            most.isBare(link.key) -> next = next.copy(bare = next.bare + link)
            start == TeamStart.JOINED && theirs.getValue(link.key).some() -> next = next.copy(held = next.held + link)
            else -> next = next.doubting(link, this, groupId)
        }
        Share.FULL
    }
    val times = incoming.times()
    val now = reach(groupId, next::share)
    val behind = times().filter { (key, t) -> now.isBare(key) && key !in next.born && (times[key] ?: 0) > t && differs(key, incoming) }
    return next.copy(behind = next.behind + behind.mapValues { times.getValue(it.key) })
}

/** This item with the secrets of [other], marked as they may be out of date. The public half goes with them. */
private fun Identity.withSecretsOf(other: Identity) = copy(
    password = other.password, privateKey = other.privateKey, passphrase = other.passphrase, publicKey = other.publicKey,
    certificate = other.certificate, hardwareKey = other.hardwareKey, secretsKept = true,
)

private fun Connection.withSecretsOf(other: Connection) =
    copy(proxy = proxy.copy(password = other.proxy.password), secretsKept = true)

/** The vault after a team merge and what to remember for the next one. Save [links] first. */
class TeamMerge(val vault: Vault, val links: TeamLinks)

/**
 * Merges in [incoming], the team's part of its file. Only items already in this phone's part for
 * the team change, and ids that are new here are added if the group leads to them after the merge.
 * The rest are left as they are.
 *
 * An item shared without its secrets only goes out, unless it came from the team, so the team can't
 * change a jump host of the user's own. One whose secrets stay as they are on each side changes, but
 * keeps the ones it has here and isn't deleted. If the user starts sharing something whose copy in the file
 * was turned away so far, the user's copy replaces that one.
 */
fun Vault.mergeTeam(groupId: String, incoming: Vault, links: TeamLinks, at: Long = now()): TeamMerge {
    val known = links.reborn(this, incoming, groupId).guarded(reach(groupId, links::share), this, this, incoming, groupId)
    val part = reach(groupId, known::share)
    // The user's own, so the team only gets to see it.
    fun mine(key: String?) = part.share(key).let { it != Share.FULL && it != Share.APART } && key !in known.born
    fun <T : Item> List<T>.over(theirs: List<T>, shares: Map<String, Share>, redate: (T, Long) -> T, same: (T, T) -> Boolean): List<T> {
        val file = theirs.filter { it.key in known.turnedAway && it.updated <= futureLimit(at) }.associateBy { it.id }
        return map { o ->
            val r = file[o.id]
            if (r == null || shares[o.id] != Share.FULL || r.updated < o.updated || same(o, r)) o else redate(o, maxOf(at, r.updated + 1))
        }
    }
    val base = copy(
        connections = connections.over(incoming.connections, part.connections, { c, t -> c.copy(updated = t) }) { c, t ->
            !differs(c.key, incoming) && (t.proxy.password == c.proxy.password || t.secretsKept && t.proxy.password.isEmpty())
        },
        identities = identities.over(incoming.identities, part.identities, { i, t -> i.copy(updated = t) }) { i, t ->
            !differs(i.key, incoming) && (t.secrets() == i.secrets() || t.secretsKept && !t.secrets().some())
        },
    )
    val haveConns = connections.associateBy { it.id }
    val secrets = secrets()
    val haveIds = identities.associateBy { it.id }
    val haveForwards = forwards.associateBy { it.id }
    fun taken(key: String?) = part.share(key).let { it == Share.APART || it != null && !mine(key) && key !in known.turnedAway }
    fun apart(key: String?) = part.share(key) == Share.APART && secrets[key].orEmpty().some()
    val conns = incoming.connections.filter { it.id !in haveConns || taken(it.key) }
        .map { if (part.connections[it.id] == Share.BARE && it.proxy.password.isEmpty()) it.copy(secretsKept = true) else it }
        .filter { !(it.deleted && apart(it.key)) }
        .map { if (apart(it.key)) it.withSecretsOf(haveConns.getValue(it.id)) else it }
    val okConns = part.connections.keys + conns.map { it.id }
    val accepted = Vault(
        groups = incoming.groups.filter { it.id == groupId },
        connections = conns,
        identities = incoming.identities.filter { it.id !in haveIds || taken(it.key) }
            // What's shared without secrets has none in the file, which doesn't mean they were removed.
            .map { i -> if (part.identities[i.id] == Share.BARE && i.secrets().all { it == null }) i.copy(secretsKept = true) else i }
            .filter { !(it.deleted && apart(it.key)) }
            .map { if (apart(it.key)) it.withSecretsOf(haveIds.getValue(it.id)) else it }
            // Offering a key to every server isn't the team's to turn on.
            .map { it.copy(offerToAll = haveIds[it.id]?.offerToAll ?: false) },
        forwards = incoming.forwards.filter { f ->
            val had = haveForwards[f.id]
            f.connectionId in okConns && (had == null || had.connectionId in part.connections)
        },
    )
    val merged = base.merge(accepted, at)
    fun remember(v: Vault) = known.afterTeamMerge(
        this, v, groupId,
        v.times().keys - secrets.keys,
    ).guarded(part, this, v, incoming, groupId)
    val now = merged.reach(groupId, remember(merged)::share)
    val kept = merged.copy(
        connections = merged.connections.filter { it.id in haveConns || it.id in now.connections },
        identities = merged.identities.filter { it.id in haveIds || it.id in now.identities },
        forwards = merged.forwards.filter { it.id in haveForwards || it.connectionId in now.connections },
    )
    val away = incoming.times().keys.filter { it in secrets && (mine(it) || apart(it)) }
    return TeamMerge(kept, remember(kept).copy(turnedAway = away.toSet()))
}

/**
 * What to write to the team's file, given [incoming], its part of the file now. Where the file has
 * a copy at least as new it's written back as it is, and so is a copy of something this phone
 * doesn't share, so phones that differ don't keep rewriting each other's.
 */
fun Vault.teamFile(groupId: String, incoming: Vault, links: TeamLinks, keepSecrets: Boolean, at: Long = now()): Vault {
    val part = reach(groupId, links::share)
    val conns = connections.filter { it.id in part.connections }
    val ids = identities.filter { it.id in part.identities }
    val whole = Vault(connections = conns, identities = ids)
    val bare = whole.withoutSecrets()
    // One whose secrets stay as they are on each side goes out with the ones the file has.
    fun <T : Item> pick(all: List<T>, stripped: List<T>, theirs: List<T>, share: Map<String, Share>, keep: (T, T) -> T): List<T> {
        val file = theirs.associateBy { it.id }
        return all.zip(stripped) { a, s ->
            val r = file[a.id]
            when {
                r != null && !a.deleted && share[a.id] == Share.APART -> keep(a, r)
                keepSecrets || share[a.id] != Share.FULL -> s
                else -> a
            }
        }
    }

    fun <T : Item> settle(mine: List<T>, theirs: List<T>, rank: (T) -> Int = { 0 }): List<T> {
        val file = HashMap<String, T>()
        for (r in theirs) if (file[r.id].let { it == null || r.updated > it.updated }) file[r.id] = r
        val out = mine.map { o ->
            val r = file.remove(o.id)
            when {
                r == null || r.updated > futureLimit(at) -> o
                o.key in links.behind && part.isBare(o.key) -> r
                r.updated < o.updated -> o
                r.updated == o.updated && rank(o) > rank(r) -> o
                else -> r
            }
        }
        return out + file.values.filter { !(it.deleted && it.updated < tombstoneCutoff(at)) }
    }
    return Vault(
        groups = settle(groups.filter { it.id == groupId }, incoming.groups.filter { it.id == groupId }),
        connections = settle(pick(conns, bare.connections, incoming.connections, part.connections, Connection::withSecretsOf), incoming.connections) { it.secretsRank() },
        identities = settle(pick(ids, bare.identities, incoming.identities, part.identities, Identity::withSecretsOf), incoming.identities) { it.secretsRank() },
        forwards = settle(forwards.filter { it.connectionId in part.connections }, incoming.forwards),
    ).teamPart(groupId)
}
