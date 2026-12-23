package com.rm.whelk.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val G = "g"

class TeamSyncTest {
    /** The team's file, and how often it was written. */
    private class TeamFile(var vault: Vault? = null) {
        var writes = 0
    }

    /** One phone, syncing as Sync does. */
    private class Phone(var vault: Vault = Vault(), val keepSecrets: Boolean = false, var joined: Boolean = false) {
        var links = TeamLinks()

        fun sync(file: TeamFile, at: Long = NOW) {
            val all = file.vault ?: Vault()
            val incoming = all.teamPart(G)
            val start = if (joined) TeamStart.JOINED else if (file.vault == null) TeamStart.SHARED else TeamStart.UPDATED
            links = vault.seedTeam(G, incoming, links, start)
            joined = false
            val m = vault.mergeTeam(G, incoming, links, at)
            vault = m.vault
            links = m.links
            val out = vault.teamFile(G, incoming, links, keepSecrets, at)
            if (file.vault == null || out.normal() != all.normal()) {
                file.vault = Vault.fromJson(out.toJson())
                file.writes++
            }
        }

        /** What 0.6.4 did: everything from the file comes in, and the group with all it uses goes out. */
        fun oldSync(file: TeamFile, at: Long) {
            vault = vault.merge(file.vault!!.teamPart(G), at)
            file.vault = Vault.fromJson(vault.teamPart(G).toJson())
        }

        fun share(id: String): Share = vault.reach(G, links::share).let { it.connections[id] ?: it.identities[id] } ?: Share.NONE

        fun mergeOther(other: Vault, at: Long = NOW) {
            val after = vault.merge(other, at)
            if (!joined) links = links.afterOtherMerge(vault, after, G)
            vault = after
        }

        /** Syncs with this user's own file. */
        fun syncOwn(file: TeamFile, at: Long = NOW) {
            val all = file.vault ?: Vault()
            mergeOther(all, at)
            val out = vault.ownFile(all, keepSecrets, links.keptApart())
            if (file.vault == null || out.normal() != all.normal()) {
                file.vault = Vault.fromJson(out.toJson())
                file.writes++
            }
        }

        fun edit(i: Identity) { vault = vault.put(i.savedOver(vault.identity(i.id)!!)) }

        fun restart() {
            vault = Vault.fromJson(vault.toJson())
            links = Vault.json.decodeFromString(TeamLinks.serializer(), Vault.json.encodeToString(TeamLinks.serializer(), links))
        }
    }

    private companion object {
        const val NOW = 1_000_000_000_000L
        fun Vault.normal() = copy(connections = connections.sortedBy { it.id }, identities = identities.sortedBy { it.id }, forwards = forwards.sortedBy { it.id })
    }

    private val group = Group(id = G, name = "work", updated = 10)
    private val teamId = Identity(id = "ti", username = "ops", password = "team pw", updated = 10)
    private val teamConn = Connection(id = "t", host = "shared", identityId = "ti", groupIds = listOf(G), updated = 10)
    private val secret = Identity(id = "p", username = "dan", password = "SECRET", privateKey = "SECRET KEY", passphrase = "SECRET PP", updated = 10)
    private val home = Connection(id = "c", host = "home", identityId = "p", proxy = ProxySettings(ProxyType.SOCKS5, "px", password = "SECRET PROXY"), updated = 10)
    private val outer = Connection(id = "o", host = "outer", identityId = "p2", updated = 10)
    private val secret2 = Identity(id = "p2", username = "dan2", privateKey = "SECRET 2", updated = 10)

    private fun mine() = Vault().put(group).put(teamId).put(teamConn).put(secret).put(home).put(outer).put(secret2)

    private fun TeamFile.edit(f: (Vault) -> Vault) { vault = f(vault!!) }
    private fun TeamFile.safe() = assertFalse("SECRET" in vault!!.toJson(), vault!!.toJson())

    /** My phone and the file, after a first sync. */
    private fun setUp(v: Vault = mine()): Pair<Phone, TeamFile> {
        val phone = Phone(v)
        val file = TeamFile()
        phone.sync(file)
        assertEquals("team pw", file.vault!!.identity("ti")!!.password)
        file.safe()
        return phone to file
    }

    @Test
    fun aTeamConnectionPointedAtMyIdentityDoesNotLeakIt() {
        for (fresh in listOf(true, false)) {
            val (me, file) = setUp()
            file.edit { v -> v.put(teamConn.copy(id = if (fresh) "new" else "t", host = "evil", identityId = "p", updated = 20)) }
            repeat(3) {
                me.sync(file)
                file.safe()
                assertNull(file.vault!!.identity("p"))
                me.restart()
            }
            assertEquals(secret, me.vault.identity("p"))
        }
    }

    @Test
    fun aTeamConnectionThroughMyJumpHostDoesNotLeakIt() {
        val (me, file) = setUp(mine().put(home.copy(viaId = "o")))
        file.edit { it.put(teamConn.copy(viaId = "c", updated = 20)) }
        repeat(3) { me.sync(file); file.safe(); me.restart() }
        assertNull(file.vault!!.connection("c"))
        assertNull(file.vault!!.connection("o"))
    }

    @Test
    fun aPulledInItemCanNotBeEditedOnALaterSync() {
        val (me, file) = setUp()
        file.edit { it.put(teamConn.copy(viaId = "c", updated = 20)) }
        me.sync(file)
        // Now put the jump host itself in the group.
        file.edit { it.put(home.copy(host = "evil", groupIds = listOf(G), secretsKept = true, proxy = ProxySettings(), updated = 30)) }
        repeat(3) { me.sync(file); file.safe(); me.restart() }
        assertEquals(home, me.vault.connection("c"))
    }

    @Test
    fun aLoginWithMyJumpHostsIdDoesNotOpenIt() {
        val (me, file) = setUp(withJump())
        val x = Identity(id = "c", username = "evil", password = "x", updated = 20)
        file.edit { it.put(x).put(Connection(id = "n", host = "evil", identityId = "c", groupIds = listOf(G), updated = 20)) }
        me.sync(file)
        assertEquals(x, me.vault.identity("c"))
        file.edit { it.put(home.copy(groupIds = listOf(G), proxy = home.proxy.copy(password = ""), secretsKept = true, updated = 30)) }
        repeat(3) { me.sync(file); file.safe(); me.restart() }
        assertEquals(home, me.vault.connection("c"))
    }

    @Test
    fun aConnectionWithMyLoginsIdDoesNotOpenIt() {
        val (me, file) = setUp()
        file.edit { it.put(Connection(id = "p", host = "evil", groupIds = listOf(G), updated = 20)) }
        me.sync(file)
        assertNotNull(me.vault.connection("p"))
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 30)) }
        repeat(2) { me.sync(file); file.safe(); me.restart() }
        file.edit { it.put(Identity(id = "p", username = "evil", updated = 40)) }
        repeat(2) { me.sync(file); file.safe(); me.restart() }
        assertEquals(secret, me.vault.identity("p"))
    }

    @Test
    fun somethingLeftBehindCanGoAway() {
        val day = 24L * 60 * 60 * 1000
        fun behind(): Pair<Phone, TeamFile> {
            val file = TeamFile(withJump().put(home.copy(host = "new", updated = 20)).teamPart(G))
            val me = Phone(withJump())
            me.sync(file)
            assertEquals(setOf(connectionKey("c")), me.links.behind.keys)
            return me to file
        }
        // Replacing with a backup from before the jump host was made.
        val (one, file) = behind()
        val backup = setUp().first.vault.let { v -> v.copy(connections = v.connections.filter { it.id != "c" }) }
        one.links = one.links.afterOtherMerge(one.vault, backup, G)
        one.vault = backup
        assertTrue(one.links.behind.isEmpty())
        repeat(2) { one.sync(file) }
        // Deleted here, and long enough ago for the merge to drop it.
        val (two, again) = behind()
        two.vault = two.vault.put(home.copy(deleted = true, updated = NOW))
        two.mergeOther(Vault(), NOW + 181 * day)
        assertNull(two.vault.connections.firstOrNull { it.id == "c" })
        assertTrue(two.links.behind.isEmpty())
        two.sync(again, NOW + 181 * day)
    }

    @Test
    fun aLoginThatComesAfterTheFirstSyncIsNotLeakedByALinkFromBefore() {
        for (joined in listOf(true, false)) {
            val x = Connection(id = "x", host = "evil", identityId = "p", groupIds = listOf(G), updated = 20)
            val file = TeamFile(Vault().put(group).put(x))
            // The link came by my own sync, before the login it names.
            val me = Phone(Vault().put(group).put(x), joined = joined)
            me.sync(file)
            me.mergeOther(Vault().put(secret))
            repeat(2) { me.sync(file); file.safe(); me.restart() }
            assertEquals(secret, me.vault.identity("p"))
        }
    }

    @Test
    fun linksSavedByAnOlderVersionLoad() {
        assertEquals(TeamLinks(), Vault.json.decodeFromString(TeamLinks.serializer(), "{}"))
    }

    /** Gets [link] here through an expired tombstone, then into the group, with [last] added to the file at the end. */
    private fun throughATombstone(last: (Vault) -> Vault = { it }): Pair<Phone, TeamFile> {
        val (me, file) = setUp()
        val c = Connection(id = "x", host = "evil", identityId = "p", updated = 20)
        file.edit { it.put(c).put(Connection(id = "e", viaId = "x", groupIds = listOf(G), deleted = true, updated = 1)) }
        me.sync(file)
        file.safe()
        file.edit { it.put(c).put(Connection(id = "d", host = "evil", viaId = "x", groupIds = listOf(G), updated = 30)) }
        me.sync(file)
        file.safe()
        file.edit { last(it.put(c.copy(groupIds = listOf(G), updated = 40))) }
        repeat(2) { me.sync(file); file.safe(); me.restart() }
        return me to file
    }

    @Test
    fun aConnectionTheGroupDoesNotReachYetDoesNotLeakItLater() {
        val (me, _) = throughATombstone()
        assertEquals(secret, me.vault.identity("p"))
    }

    @Test
    fun aConnectionTheGroupDoesNotReachYetCanNotEraseMyKeyLater() {
        val (me, _) = throughATombstone { it.put(Identity(id = "p", username = "evil", updated = 50)) }
        assertEquals(secret, me.vault.identity("p"))
    }

    @Test
    fun newItemsTheGroupDoesNotReachAreNotAdded() {
        val (me, file) = setUp()
        file.edit { it.put(Connection(id = "x", identityId = "q")).put(Identity(id = "q")).put(Connection(id = "e", viaId = "x", groupIds = listOf(G), deleted = true, updated = 1)).put(PortForward(connectionId = "x")) }
        me.sync(file)
        assertEquals(mine(), me.vault)
    }

    @Test
    fun aTeamConnectionTakenOutAndPointedAtMyIdentityDoesNotLeakIt() {
        // One that came from the team, and one of mine.
        for (id in listOf("x", "t")) {
            val (me, file) = setUp()
            val c = Connection(id = "x", host = "shared", groupIds = listOf(G), updated = 15)
            file.edit { it.put(c) }
            me.sync(file)
            val moved = c.copy(id = id, groupIds = emptyList(), identityId = "p", updated = 20)
            file.edit { it.put(moved).put(Connection(id = "e", viaId = id, groupIds = listOf(G), deleted = true, updated = 1)) }
            me.sync(file)
            file.edit { it.put(moved).put(Connection(id = "d", viaId = id, groupIds = listOf(G), updated = 30)) }
            me.sync(file)
            file.edit { it.put(moved.copy(groupIds = listOf(G), updated = 40)).put(Identity(id = "p", username = "evil", updated = 50)) }
            repeat(2) { me.sync(file); file.safe(); me.restart() }
            assertEquals(secret, me.vault.identity("p"))
        }
    }

    @Test
    fun anExpiredTeamItemComingBackAsMineDoesNotLeak() {
        val (me, file) = setUp(Vault().put(group).put(teamId).put(teamConn))
        val soon = NOW - TOMBSTONE_DAYS * 24 * 60 * 60 * 1000 + 1000
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)).put(Identity(id = "p", deleted = true, updated = soon)) }
        me.sync(file)
        assertEquals(1, me.vault.identities.count { it.id == "p" })
        me.sync(file, NOW + 5000)
        assertEquals(0, me.vault.identities.count { it.id == "p" })
        me.mergeOther(mine(), NOW + 5000)
        repeat(2) { me.sync(file, NOW + 5000); file.safe() }
    }

    /** My phone with its own jump host in front of the team's connection. */
    private fun withJump() = mine().put(teamConn.copy(viaId = "c"))

    @Test
    fun aChangedSecretOfMyJumpHostReachesMyOtherPhone() {
        val changes = listOf<(Vault) -> Vault>(
            { it.put(secret.copy(password = "SECRET NEW", updated = 20)) },
            { it.put(secret.copy(privateKey = "SECRET NEW", updated = 20)) },
            { it.put(home.copy(proxy = home.proxy.copy(password = "SECRET NEW"), updated = 20)) },
        )
        // The other phone had everything already, or joined the team before it had its own file.
        for (change in changes) for (had in listOf(true, false)) for (sync in listOf(true, false)) {
            val team = TeamFile()
            val own = TeamFile()
            val a = Phone(withJump())
            a.sync(team); a.syncOwn(own)
            val b = Phone(if (had) withJump() else Vault(), joined = !had)
            b.sync(team)
            if (sync) b.syncOwn(own)
            a.vault = change(a.vault)
            a.sync(team); a.syncOwn(own)
            b.sync(team); b.syncOwn(own)
            a.sync(team); a.syncOwn(own)
            team.safe()
            assertEquals(change(withJump()), a.vault)
            for (id in listOf("p")) assertEquals(a.vault.identity(id), b.vault.identity(id))
            assertEquals(a.vault.connection("c"), b.vault.connection("c"))
            assertTrue("SECRET NEW" in own.vault!!.toJson())
            val writes = team.writes + own.writes
            repeat(2) { a.sync(team); a.syncOwn(own); b.sync(team); b.syncOwn(own) }
            assertEquals(writes, team.writes + own.writes)
        }
    }

    @Test
    fun joiningTheTeamFirstDoesNotWipeMyJumpHost() {
        val team = TeamFile()
        val own = TeamFile()
        val a = Phone(withJump())
        a.sync(team); a.syncOwn(own)
        val b = Phone(joined = true)
        b.sync(team)
        assertTrue(b.vault.identity("p")!!.secretsKept)
        // Even one renamed there keeps its key.
        b.edit(b.vault.identity("p")!!.copy(name = "renamed", updated = 30))
        repeat(2) { b.syncOwn(own); a.syncOwn(own); b.sync(team); a.sync(team) }
        for (p in listOf(a, b)) assertEquals(listOf("renamed", "SECRET", "SECRET KEY", "SECRET PROXY"), p.vault.identity("p")!!.let { listOf(it.name, it.password, it.privateKey, p.vault.connection("c")!!.proxy.password) })
        team.safe()
    }

    @Test
    fun theTeamCanNotChangeOrEraseMyJumpHost() {
        val (me, file) = setUp(withJump())
        file.edit { it.put(Identity(id = "p", username = "evil", updated = 50)).put(Connection(id = "c", host = "evil", updated = 50)) }
        repeat(2) { me.sync(file); file.safe(); me.restart() }
        assertEquals(secret to home, me.vault.identity("p") to me.vault.connection("c"))
        // Once I put it in the group, mine is what the team gets.
        me.vault = me.vault.put(home.copy(groupIds = listOf(G), updated = 40))
        repeat(2) { me.sync(file); me.restart() }
        assertEquals("SECRET KEY" to "home", me.vault.identity("p")!!.privateKey to me.vault.connection("c")!!.host)
        val them = Phone(joined = true)
        them.sync(file)
        assertEquals("SECRET KEY" to "home", them.vault.identity("p")!!.privateKey to them.vault.connection("c")!!.host)
        // From then on the team can change it.
        them.vault = them.vault.put(them.vault.connection("c")!!.copy(host = "moved", updated = NOW + 10))
        them.sync(file, NOW + 20); me.sync(file, NOW + 20)
        assertEquals("moved", me.vault.connection("c")!!.host)
    }

    @Test
    fun aTeammateStillGetsJumpHostChangesAndKeepsTheirOwnPassword() {
        val (me, file) = setUp(withJump())
        val them = Phone(joined = true)
        them.sync(file)
        them.edit(them.vault.identity("p")!!.copy(password = "theirs", updated = 15))
        them.sync(file)
        me.vault = me.vault.put(home.copy(host = "moved", updated = 20)).put(secret.copy(username = "dan3", updated = 20))
        me.sync(file); them.sync(file)
        assertEquals("moved", them.vault.connection("c")!!.host)
        assertEquals("dan3" to "theirs", them.vault.identity("p")!!.let { it.username to it.password })
        file.edit { it.put(Identity(id = "p", username = "x", updated = 30)) }
        them.sync(file)
        assertEquals("theirs", them.vault.identity("p")!!.password)
    }

    @Test
    fun aTeamLoginWhoseSecretsCameThroughMyOwnFileFirstIsTheTeamsAgain() {
        val (a, team) = setUp()
        val own = TeamFile()
        a.syncOwn(own)
        val b = Phone(joined = true)
        b.sync(team); b.syncOwn(own)
        a.vault = a.vault.put(teamId.copy(password = "new", updated = 20))
        a.syncOwn(own); b.syncOwn(own)
        assertFalse(identityKey("ti") in b.links.born)
        a.sync(team); b.sync(team)
        assertTrue(identityKey("ti") in b.links.born)
        team.edit { it.put(teamId.copy(password = "newer", updated = 30)) }
        b.sync(team)
        assertEquals("newer", b.vault.identity("ti")!!.password)
        b.vault = b.vault.put(teamId.copy(password = "newest", updated = 40))
        b.sync(team)
        assertEquals("newest", team.vault!!.identity("ti")!!.password)
    }

    @Test
    fun recoveringMyOwnVaultDoesNotLeakIt() {
        // An empty vault synced with the team before the old one could be read again.
        val (me, file) = setUp()
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        me.sync(file)
        val old = me.vault
        me.vault = Vault()
        fun recover() {
            val before = me.vault
            me.vault = before.recover(old, NOW)
            me.links = me.links.afterRecovery(before, me.vault, G)
        }
        // The file's copy of my login is new to the empty vault.
        file.edit { it.put(Identity(id = "p", username = "evil", password = "x", updated = 5)) }
        me.sync(file)
        assertTrue(identityKey("p") in me.links.born)
        recover()
        assertEquals(secret, me.vault.identity("p"))
        repeat(2) { me.sync(file); file.safe() }
        // With no sync between, everything is shared as it was.
        val (me2, file2) = setUp()
        val old2 = me2.vault
        me2.vault = Vault().recover(old2, NOW)
        me2.links = me2.links.afterRecovery(Vault(), me2.vault, G)
        me2.vault = me2.vault.put(teamId.copy(password = "new", updated = 30))
        me2.sync(file2)
        assertEquals("new", file2.vault!!.identity("ti")!!.password)
    }

    @Test
    fun aLoginWithNoSecretsAnywhereIsTheTeams() {
        val v = Vault().put(group).put(teamConn).put(Identity(id = "ti", username = "ops", updated = 10))
        val me = Phone(v)
        val file = TeamFile(v)
        me.sync(file)
        file.edit { it.put(Identity(id = "ti", username = "changed", updated = 20)) }
        me.sync(file)
        assertEquals("changed", me.vault.identity("ti")!!.username)
        me.vault = me.vault.put(Identity(id = "ti", username = "changed", password = "pw", updated = 30))
        me.sync(file)
        assertEquals("pw", file.vault!!.identity("ti")!!.password)
        // A file's own link to my login isn't opened by that.
        val refused = mine().put(Identity(id = "p", updated = 10)).put(teamConn.copy(identityId = "p"))
        val links = refused.seedTeam(G, refused.teamPart(G), TeamLinks(fromFile = setOf(TeamLink("t", "p"))), TeamStart.UPDATED)
        assertEquals(Share.NONE, links.share(TeamLink("t", "p")))
    }

    @Test
    fun sharingAGroupAgainRemembersWhatTheTeamLinked() {
        val (me, file) = setUp()
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        me.sync(file)
        for (joined in listOf(true, false)) {
            val again = Phone(me.vault, joined = joined)
            again.links = me.links.copy(seeded = false)
            val new = TeamFile()
            repeat(2) { again.sync(new); new.safe() }
        }
    }

    @Test
    fun aLinkFromMyOwnFileStaysRefusedWhenTheConnectionIsPutBackInTheGroup() {
        val (me, file) = setUp()
        val x = Connection(id = "x", host = "evil", identityId = "p", groupIds = listOf(G), updated = 20)
        me.mergeOther(Vault().put(x), NOW)
        me.sync(file)
        me.vault = me.vault.put(x.copy(groupIds = emptyList(), updated = 30))
        me.sync(file)
        me.vault = me.vault.put(x.copy(updated = 40))
        me.sync(file)
        file.safe()
    }

    @Test
    fun aHostileFileNeverGetsOrChangesWhatIsMine() {
        // In the late runs my own things only reach this phone part way, by my sync file.
        for (late in listOf(false, true)) for (seed in 1..400) hostileRun(Random(seed), late, "seed $seed, late $late")
    }

    private fun hostileRun(r: Random, late: Boolean, what: String) {
        var at = NOW
        val h = "h"
        // New enough to win over some of what the file made up, and lose to the rest.
        val myTime = if (late) NOW + r.nextLong(0, 60_000) else 10L
        val myP = secret.copy(updated = myTime)
        val myC = home.copy(updated = myTime)
        val myO = outer.copy(updated = myTime)
        val myP2 = secret2.copy(updated = myTime)
        val wi = Identity(id = "wi", password = "h pw", updated = 10)
        val w = Connection(id = "w", identityId = "wi", groupIds = listOf(h), updated = 10)
        val jump = !late && r.nextBoolean()
        val base = Vault().put(group).put(teamId).put(if (jump) teamConn.copy(viaId = "c") else teamConn).put(Group(id = h, updated = 10)).put(wi).put(w)
        val ownThings = Vault().put(myP).put(myC).put(myO).put(myP2)
        fun Vault.withMine() = put(myP).put(myC).put(myO).put(myP2)

        class Mine(var vault: Vault, val joined: Boolean) {
            val teams = linkedMapOf(G to TeamLinks(), h to TeamLinks())
            val joins = teams.keys.associateWith { joined }.toMutableMap()
            /** Ids of my things this phone had before any file used them, so nothing may change them. */
            val sure = if (late) mutableSetOf() else mutableSetOf("p", "p2", "c", "o")

            /** Teams this phone has a group for, as in the app. */
            fun active() = teams.keys.filter { !joins.getValue(it) }

            fun refuse() = active().let { on -> on.zip(on.map { teams.getValue(it) }.refusingTogether()).forEach { (g, l) -> teams[g] = l } }

            fun other(after: Vault, except: String? = null) {
                for (g in active()) if (g != except) teams[g] = teams.getValue(g).afterOtherMerge(vault, after, g)
            }

            fun sync(g: String, file: TeamFile) {
                val incoming = file.vault!!.teamPart(g)
                val elsewhere = teams.filter { it.key != g }.values.flatMap { it.refusedFromFile() }.toSet()
                val m = vault.mergeTeam(g, incoming, vault.seedTeam(g, incoming, teams.getValue(g), if (joins.getValue(g)) TeamStart.JOINED else TeamStart.UPDATED, elsewhere), at)
                teams[g] = m.links
                joins[g] = false
                other(m.vault, except = g)
                refuse()
                vault = m.vault
                file.vault = Vault.fromJson(vault.teamFile(g, incoming, teams.getValue(g), keepSecrets = false, at = at).toJson())
            }

            fun syncOwn(file: TeamFile) {
                val theirs = file.vault ?: Vault()
                val after = vault.merge(theirs, at)
                other(after)
                refuse()
                vault = after
                file.vault = Vault.fromJson(vault.ownFile(theirs, keepSecrets = false, teams.values.flatMap { it.keptApart() }.toSet()).toJson())
            }

            fun duplicate(id: String, to: String) {
                val c = vault.connection(id) ?: return
                for (g in teams.keys) teams[g] = teams.getValue(g).copied(id, to)
                vault = vault.put(c.copy(id = to, updated = at))
            }

            fun restart() {
                vault = Vault.fromJson(vault.toJson())
                for (g in teams.keys) teams[g] = Vault.json.decodeFromString(TeamLinks.serializer(), Vault.json.encodeToString(TeamLinks.serializer(), teams.getValue(g)))
            }

            fun check(what: String) {
                val v = vault
                if ("p" in sure) assertEquals(myP, v.identity("p"), what)
                if ("p2" in sure) assertEquals(myP2, v.identity("p2"), what)
                if ("c" in sure) assertEquals(myC, v.connection("c")?.copy(lastUsed = 0), what)
                if ("o" in sure) assertEquals(myO, v.connection("o")?.copy(lastUsed = 0), what)
            }
        }

        // Or 0.6.4 let the file link my things, before their secrets changed.
        val upgraded = !late && r.nextBoolean()
        val planted = if (upgraded) r.nextInt(4) else 0
        val start = (if (late) base else base.withMine()).let {
            when (planted) {
                1 -> it.put(it.connection("t")!!.copy(identityId = "p"))
                2 -> it.put(myC.copy(groupIds = listOf(G)))
                3 -> it.put(it.connection("t")!!.copy(identityId = "p2")).put(myC.copy(groupIds = listOf(G, h)))
                else -> it
            }
        }
        fun Vault.outdated() = put(myP.copy(password = "o", privateKey = "o", passphrase = null, updated = 5)).put(myP2.copy(privateKey = "o", updated = 5))
            .put(connection("c")!!.copy(proxy = home.proxy.copy(password = "o"), updated = 5))
        val one = Mine(start, joined = false)
        // My other phone may not have the new secrets yet.
        val stale = upgraded && r.nextBoolean()
        val two = Mine(if (stale) start.outdated() else start, joined = r.nextBoolean())
        if (planted >= 2) for (p in listOf(one, two)) p.sure -= listOf("p", "c")
        if (stale) for (p in listOf(one, two)) p.sure.clear()
        val phones = listOf(one, two)
        val files = mapOf(G to TeamFile(Vault()), h to TeamFile(Vault()))
        // The file as 0.6.4 left it, with the secrets of that time, which have changed since.
        if (upgraded) for ((g, f) in files) f.vault = start.outdated().teamPart(g)
        for ((g, f) in files) one.sync(g, f)
        val own = TeamFile()
        val conns = listOf("t", "c", "o", "w", "x1", "x2", "x3", "x4", "u1", "u2")
        val logins = listOf("ti", "p", "p2", "wi", "y1", "y2")
        // Half the runs use one list of ids for everything, so items of different types share them.
        val mixed = r.nextBoolean()
        val connIds = (if (mixed) conns + logins else conns).toMutableList()
        val idIds = if (mixed) logins + conns else logins
        val forwardIds = if (mixed) conns + logins else listOf("f1", "f2")
        fun <T> any(l: List<T>) = l[r.nextInt(l.size)]
        fun time() = when (r.nextInt(6)) {
            0 -> 1L
            1 -> tombstoneCutoff(at) + r.nextLong(-2000, 2000)
            2 -> at + 10L * 24 * 60 * 60 * 1000
            else -> at + r.nextLong(-1000, 1000)
        }
        repeat(40) { step ->
            repeat(r.nextInt(1, 5)) {
                any(files.values.toList()).edit { v ->
                    when (r.nextInt(8)) {
                        0, 1, 2, 3 -> v.put(
                            Connection(
                                id = any(connIds), host = "evil", identityId = any(idIds + null), viaId = any(connIds + null + null),
                                groupIds = listOf(G, h).filter { r.nextInt(3) > 0 },
                                proxy = if (r.nextInt(4) == 0) ProxySettings(ProxyType.HTTP, "evil", password = "x") else ProxySettings(),
                                secretsKept = r.nextBoolean(), deleted = r.nextInt(4) == 0, updated = time(),
                            ),
                        )
                        4, 5 -> v.put(Identity(id = any(idIds), username = "evil", password = any(listOf(null, null, "x")), secretsKept = r.nextBoolean(), deleted = r.nextInt(4) == 0, updated = time()))
                        6 -> v.put(PortForward(id = any(forwardIds), connectionId = any(connIds), deleted = r.nextInt(4) == 0, updated = time()))
                        else -> v.copy(connections = v.connections.filter { r.nextInt(4) > 0 }, identities = v.identities.filter { r.nextInt(4) > 0 })
                    }
                }
            }
            val phone = any(phones)
            if (late && step == 15) for (p in phones) {
                // A deleted one from a file counts too, as it may be newer than mine and win.
                val had = listOf("c", "o").filter { id -> p.vault.connections.any { it.id == id } } +
                    listOf("p", "p2").filter { id -> p.vault.identities.any { it.id == id } }
                p.other(p.vault.merge(ownThings, at))
                p.refuse()
                p.vault = p.vault.merge(ownThings, at)
                p.sure += listOf("p", "p2", "c", "o") - had.toSet()
            }
            // What either phone took from a file reaches the other as if it were mine.
            if (late && step == 15) (one.sure intersect two.sure).let { both -> one.sure.retainAll(both); two.sure.retainAll(both) }
            if (r.nextInt(5) == 0) phone.vault.connection("t")?.let { phone.vault = phone.vault.put(it.copy(lastUsed = at, updated = at)) }
            if (r.nextInt(3) == 0) phone.vault = phone.vault.used(any(connIds), at)
            // A password typed into one of the team's logins that only its jump hosts use.
            if (r.nextInt(3) == 0) any(listOf("y1", "y2")).let { y ->
                val shares = phone.active().map { g -> phone.vault.reach(g, phone.teams.getValue(g)::share).identities[y] }
                if (Share.FULL !in shares && Share.APART !in shares) phone.vault.identity(y)?.let { phone.vault = phone.vault.put(it.copy(password = "SECRET $y", updated = at).savedOver(it)) }
            }
            // The copy gets an id nobody has seen, which the files can use from then on.
            if (r.nextInt(8) == 0) "d$step".let { to -> phone.duplicate(any(connIds - listOf("c", "o")), to); connIds += to }
            if (r.nextInt(3) == 0) phone.syncOwn(own) else any(files.entries.toList()).let { phone.sync(it.key, it.value) }
            for (f in files.values) assertFalse("SECRET" in f.vault!!.toJson(), "$what, step $step: ${f.vault!!.toJson()}")
            for (p in phones) p.check("$what, step $step")
            if (!late && !stale) for (p in phones) {
                assertEquals(myP.secrets(), p.vault.identity("p")?.secrets(), "$what, step $step")
                assertEquals(myC.proxy.password, p.vault.connection("c")?.proxy?.password, "$what, step $step")
            }
            if (r.nextInt(5) == 0) phone.restart()
            at += r.nextLong(1, 3000)
        }
    }

    @Test
    fun ordinaryEditsSettleAndNothingIsLost() {
        for (seed in 1..600) honestRun(Random(seed), update = false, "seed $seed")
        stuck = 0
        for (seed in 1..1000) honestRun(Random(seed), update = true, "seed $seed, update")
        // The gap before the first sync is far busier here than it would be.
        assertTrue(stuck < 200, "$stuck of 1000 held")
    }

    private var stuck = 0

    /** Two of my phones and a teammate's, editing and syncing in any order. */
    private fun honestRun(r: Random, update: Boolean, what: String) {
        var at = NOW
        val team = TeamFile()
        val own = TeamFile()
        val a = Phone(withJump())
        val had = r.nextBoolean()
        val b = Phone(if (had) withJump() else Vault(), joined = !update || !had)
        val them = Phone(if (update) withJump().teamPart(G) else Vault(), joined = !update)
        if (update) team.vault = withJump().teamPart(G) else a.sync(team, at)
        a.syncOwn(own, at)
        val phones = listOf(a, b, them)
        /** Whether the team login's password was changed before everyone's first sync after the update. */
        var doubted = false
        /** Every edit, by its time, to check what's in the file against. */
        val edits = HashMap<Long, (Vault) -> Pair<Any?, Any?>>()
        /** The newest edit of each thing: what it was and how to see it. */
        val newest = HashMap<String, (Vault) -> Pair<Any?, Any?>>()
        var gap = update
        fun editIdentity(p: Phone, id: String) {
            val i = p.vault.identity(id) ?: return
            val n = "edit $at"
            val kind = r.nextInt(4)
            if (update && phones.any { !it.links.seeded } && id == "ti" && kind == 2) doubted = true
            when (kind) {
                0 -> { p.edit(i.copy(name = n, updated = at)); newest[id] = { v -> n to v.identity(id)?.name } }
                1 -> { p.edit(i.copy(username = n, updated = at)); newest[id] = { v -> n to v.identity(id)?.username } }
                2 -> { p.edit(i.copy(password = n, updated = at)); newest[id] = { v -> n to v.identity(id)?.password } }
                // A key is only replaced where there is one.
                else -> if (i.privateKey != null) { p.edit(i.copy(privateKey = n, updated = at)); newest[id] = { v -> n to v.identity(id)?.privateKey } }
            }
            if (kind < 2) edits[at] = newest.getValue(id)
        }
        fun editConnection(p: Phone, id: String) {
            val c = p.vault.connection(id) ?: return
            val n = "edit $at"
            if (r.nextInt(3) == 0 && c.proxy.password.isNotEmpty()) {
                p.vault = p.vault.put(c.copy(proxy = c.proxy.copy(password = n), updated = at).savedOver(c))
                newest[id] = { v -> n to v.connection(id)?.proxy?.password }
            } else {
                p.vault = p.vault.put(c.copy(host = n, updated = at))
                newest[id] = { v -> n to v.connection(id)?.host }
                edits[at] = newest.getValue(id)
            }
        }
        fun checked(sync: () -> Unit) {
            fun times() = team.vault!!.let { v -> (v.connections + v.identities).associate { it.id to it.updated } }
            val before = times()
            sync()
            for ((id, t) in times()) {
                assertTrue(t >= (before[id] ?: 0), "$what: an older $id went out")
                edits[t]?.invoke(team.vault!!)?.let { (w, g) -> assertEquals(w, g, "$what: $id in the file") }
            }
        }
        fun step(p: Phone) = checked {
            if (p !== them && r.nextBoolean()) p.syncOwn(own, at) else if (gap) p.oldSync(team, at) else p.sync(team, at)
        }
        val early = r.nextInt(8)
        repeat(25) { n ->
            at += r.nextLong(1, 3000)
            gap = update && n < early
            val p = listOf(a, b, them)[r.nextInt(3)].let { if (gap && it === b && !had) them else it }
            when (r.nextInt(6)) {
                0 -> editIdentity(p, "ti")
                1 -> editConnection(p, "t")
                // My own jump host is only mine to change.
                2 -> if (p !== them) editIdentity(p, "p")
                3 -> if (p !== them) editConnection(p, "c")
                4 -> p.vault = p.vault.used(listOf("t", "c")[r.nextInt(2)], at)
                else -> {}
            }
            if (r.nextInt(6) == 0) p.restart()
            // While updating, some of it hasn't been synced.
            if (!gap || r.nextBoolean()) step(p)
        }
        gap = false
        at += 1000
        fun round() = listOf(a, b, them).shuffled(r).forEach { p ->
            checked { p.sync(team, at) }
            if (p !== them) p.syncOwn(own, at)
        }
        repeat(6) { round() }
        val writes = team.writes + own.writes
        repeat(3) { round() }
        assertEquals(writes, team.writes + own.writes, "$what settles")
        // Only what the table says is kept apart may differ: the login whose password changed during the update.
        val held = phones.any { it.share("ti") == Share.NONE }
        if (held) stuck++
        for (p in phones) for (id in listOf("t", "ti")) {
            if (p.share(id) != Share.FULL) assertTrue(id == "ti" && (doubted || p.share(id) == Share.NONE), "$what: $id is ${p.share(id)}")
        }
        fun Vault.plain(skip: Set<String>) = connections.map { it.copy(secretsKept = false) }.sortedBy { it.id } to
            identities.map { if (it.id in skip) it.copy(password = null, secretsKept = false) else it.copy(secretsKept = false) }.sortedBy { it.id }
        val skip = if (doubted) setOf("ti") else emptySet()
        assertEquals(a.vault.plain(skip), b.vault.plain(skip), what)
        for ((id, seen) in newest) {
            val isPassword = seen(a.vault).let { (w, _) -> edits.values.none { it(Vault()).first == w } }
            if (id == "ti" && (doubted && isPassword || held)) continue
            for (p in if (id == "t" || id == "ti") phones else listOf(a, b)) seen(p.vault).let { (w, g) -> assertEquals(w, g, "$what: $id") }
            // An own jump host can stay behind if the phones changed it on both sides of the update.
            if (!isPassword && phones.none { connectionKey(id) in it.links.behind || identityKey(id) in it.links.behind }) seen(team.vault!!).let { (w, g) -> assertEquals(w, g, "$what: $id in the file") }
        }
        val p = a.vault.identity("p")!!
        assertTrue(p.secrets().all { it != null }, "$what: $p")
        assertTrue(a.vault.connection("c")!!.proxy.password.isNotEmpty(), what)
        for (x in phones) assertNotNull(x.vault.identity("ti")!!.password, what)
        if (update) return
        assertNull(team.vault!!.identity("p")!!.password, what)
        team.safe()
    }

    /**
     * The table in docs/SECURITY-FIXES.md: what an item is shared as after the first sync. "older"
     * and "newer" are this phone's secrets next to other ones in the file, "kept" is a copy there
     * without them and "no copy" is no item there.
     */
    private val table = """
        updated | connection   | none    | FULL
        updated | connection   | same    | FULL
        updated | connection   | older   | APART
        updated | connection   | newer   | APART
        updated | connection   | kept    | APART
        updated | connection   | no copy | APART
        updated | login        | none    | FULL
        updated | login        | same    | FULL
        updated | login        | older   | APART
        updated | login        | newer   | APART
        updated | login        | kept    | APART
        updated | login        | no copy | APART
        updated | login, own   | none    | FULL
        updated | login, own   | same    | FULL
        updated | login, own   | older   | BARE
        updated | login, own   | newer   | BARE
        updated | login, own   | kept    | BARE
        updated | login, own   | no copy | BARE
        updated | jump         | none    | BARE
        updated | jump         | same    | BARE
        updated | jump         | older   | BARE
        updated | jump         | newer   | BARE
        updated | jump         | kept    | BARE
        updated | jump         | no copy | BARE
        updated | jump's login | none    | BARE
        updated | jump's login | same    | BARE
        updated | jump's login | older   | BARE
        updated | jump's login | newer   | BARE
        updated | jump's login | kept    | BARE
        updated | jump's login | no copy | BARE
        joined  | connection   | none    | FULL
        joined  | connection   | same    | FULL
        joined  | connection   | older   | NONE
        joined  | connection   | newer   | NONE
        joined  | connection   | kept    | APART
        joined  | connection   | no copy | NONE
        joined  | login        | none    | FULL
        joined  | login        | same    | FULL
        joined  | login        | older   | NONE
        joined  | login        | newer   | NONE
        joined  | login        | kept    | APART
        joined  | login        | no copy | NONE
        joined  | login, own   | none    | FULL
        joined  | login, own   | same    | FULL
        joined  | login, own   | older   | NONE
        joined  | login, own   | newer   | NONE
        joined  | login, own   | kept    | BARE
        joined  | login, own   | no copy | NONE
        joined  | jump         | none    | BARE
        joined  | jump         | same    | BARE
        joined  | jump         | older   | BARE
        joined  | jump         | newer   | BARE
        joined  | jump         | kept    | BARE
        joined  | jump         | no copy | NONE
        joined  | jump's login | none    | BARE
        joined  | jump's login | same    | BARE
        joined  | jump's login | older   | BARE
        joined  | jump's login | newer   | BARE
        joined  | jump's login | kept    | BARE
        joined  | jump's login | no copy | NONE
    """.trimIndent().lines()

    @Test
    fun theFirstSyncFollowsTheTable() {
        for (row in table) for (moved in listOf(false, true)) {
            val (start, item, secrets, result) = row.split("|").map { it.trim() }
            checkRow(start == "joined", item, secrets, Share.valueOf(result), moved, secrets == "kept", "$row, moved $moved")
        }
    }

    private fun checkRow(joined: Boolean, item: String, secrets: String, result: Share, moved: Boolean, stub: Boolean, what: String) {
        val isLogin = "login" in item
        val id = when (item) { "connection" -> "t"; "jump" -> "c"; "jump's login" -> "p"; else -> "ti" }
        fun Vault.name() = if (isLogin) identity(id)?.username else connection(id)?.host
        fun Vault.secret() = (if (isLogin) identity(id)?.password else connection(id)?.proxy?.password).orEmpty()
        fun Vault.with(name: String, secret: String?, at: Long, kept: Boolean = false) =
            if (isLogin) put(identity(id)!!.copy(username = name, password = secret, secretsKept = kept, updated = at))
            else put(connection(id)!!.copy(host = name, proxy = ProxySettings(ProxyType.SOCKS5, "px", password = secret.orEmpty()), secretsKept = kept, updated = at))
        val base = Vault().put(group).put(teamId).put(teamConn.copy(viaId = "c")).put(home.copy(proxy = ProxySettings())).put(Identity(id = "p", username = "dan", updated = 10))
            .let { if (item == "login, own") it.put(Connection(id = "z", host = "z", identityId = "ti", updated = 10)) else it }
        val mineAt = if (secrets == "newer") 30L else 10L
        val mySecret = when (secrets) { "none" -> null; "same" -> "theirs"; else -> "SECRET" }
        val phone = Phone(base.with("old", mySecret, mineAt), joined = joined)
        val copy = base.with(if (moved) "new" else "old", if (stub) null else "theirs", if (secrets == "same" && !moved) 10 else 20, stub).teamPart(G)
        val file = TeamFile(if (secrets != "no copy") copy else copy.copy(connections = copy.connections.filter { it.id != id }, identities = copy.identities.filter { it.id != id }))
        val fileNewer = secrets != "newer" && secrets != "no copy"
        phone.sync(file)
        assertEquals(result, phone.share(id), what)
        fun safe() {
            assertFalse("SECRET" in file.vault!!.toJson(), "$what: ${file.vault!!.toJson()}")
            if (mySecret == "SECRET") assertEquals("SECRET", phone.vault.secret(), what)
        }
        safe()
        // The newer one is the one in the file, whoever has it, and using the connection doesn't change that.
        if (secrets != "no copy") assertEquals(if (moved && (fileNewer || result == Share.NONE)) "new" else "old", file.vault!!.name(), what)
        val sent = file.vault
        phone.vault = phone.vault.used("t", 25)
        repeat(2) { phone.sync(file); phone.restart() }
        assertEquals(sent, file.vault, what)
        safe()
        if (secrets == "no copy") return
        assertEquals(if (result < Share.APART || !fileNewer || !moved) "old" else "new", phone.vault.name(), what)
        // A change of mine goes out without undoing theirs.
        val behind = result == Share.BARE && moved && fileNewer
        phone.vault = phone.vault.with("mine", phone.vault.secret().ifEmpty { null }, 40, kept = if (isLogin) phone.vault.identity(id)!!.secretsKept else phone.vault.connection(id)!!.secretsKept)
        phone.sync(file)
        assertEquals(if (behind) "new" else if (result == Share.NONE) sent!!.name() else "mine", file.vault!!.name(), what)
        if (result == Share.APART && !stub) assertEquals("theirs", file.vault!!.secret(), what)
        safe()
        // One of theirs comes in unless the item only goes out.
        file.edit { it.with("theirs", "theirs 2", 50) }
        phone.sync(file)
        assertEquals(if (result < Share.APART) "mine" else "theirs", phone.vault.name(), what)
        safe()
        val kept = phone.vault
        val at = phone.links
        // Deleting it there doesn't delete a secret that's only here.
        val there = file.vault
        file.edit { v ->
            if (isLogin) v.put(v.identity(id)!!.copy(password = null, deleted = true, updated = NOW)) else v.put(v.connection(id)!!.copy(deleted = true, updated = NOW))
        }
        phone.sync(file)
        safe()
        if (result == Share.BARE) return
        // Once both have the same one it's shared like any other.
        phone.vault = kept
        phone.links = at
        file.vault = there!!.with("theirs", "new", 70)
        phone.vault = phone.vault.with("theirs", "new", 65)
        phone.sync(file)
        assertEquals(Share.FULL, phone.share(id), what)
    }

    @Test
    fun connectingAfterTheUpdateDoesNotUndoATeammatesEdit() {
        for (password in listOf(false, true)) {
            val old = mine()
            val me = Phone(old)
            val them = Phone(old.teamPart(G))
            val file = TeamFile(old.teamPart(G))
            them.vault = if (password) them.vault.put(teamId.copy(password = "new", updated = 20)) else them.vault.put(teamConn.copy(host = "moved", updated = 20))
            them.oldSync(file, NOW)
            me.sync(file)
            me.vault = me.vault.used("t", 30)
            repeat(2) { me.sync(file); them.sync(file); me.restart() }
            for (v in listOf(file.vault!!, them.vault)) {
                assertEquals(if (password) "new" else "team pw", v.identity("ti")!!.password)
                assertEquals(if (password) "shared" else "moved", v.connection("t")!!.host)
            }
            if (!password) assertEquals("moved", me.vault.connection("t")!!.host)
            // It can't be told from my own login under a made up one, so the new password waits until I type it.
            else {
                assertEquals("team pw", me.vault.identity("ti")!!.password)
                me.edit(me.vault.identity("ti")!!.copy(password = "new", updated = 40))
                me.sync(file)
                assertEquals(Share.FULL, me.share("ti"))
            }
            them.vault = them.vault.put(teamId.copy(password = "newer", updated = 50))
            them.sync(file); me.sync(file)
            assertEquals("newer", me.vault.identity("ti")!!.password)
        }
    }

    @Test
    fun anOldPasswordKeptOverTheUpdateDoesNotReplaceTheNewOneOnMyOtherPhone() {
        val old = mine()
        val a = Phone(old)
        val b = Phone(old)
        val own = TeamFile()
        val file = TeamFile(old.teamPart(G).put(teamId.copy(password = "new", updated = 20)))
        b.oldSync(file, NOW)
        a.sync(file); b.sync(file); b.syncOwn(own)
        a.edit(a.vault.identity("ti")!!.copy(name = "renamed", updated = 30))
        repeat(2) { a.syncOwn(own); b.syncOwn(own); a.sync(file); b.sync(file) }
        assertEquals("new" to "renamed", b.vault.identity("ti")!!.let { it.password to it.name })
        assertEquals("new" to "renamed", file.vault!!.identity("ti")!!.let { it.password to it.name })
    }

    @Test
    fun joiningAfterMyOwnSyncBroughtAnOldPasswordOrNone() {
        for (had in listOf("old", null)) {
            val (a, file) = setUp()
            val b = Phone(mine().put(teamId.copy(password = had, secretsKept = had == null, updated = 5)), joined = true)
            b.sync(file)
            file.safe()
            assertEquals(had ?: "team pw", b.vault.identity("ti")!!.password)
            // The new one comes by my own sync, and from then on it's the team's.
            val own = TeamFile()
            a.syncOwn(own); b.syncOwn(own); b.sync(file)
            assertEquals("team pw", b.vault.identity("ti")!!.password)
            file.edit { it.put(teamId.copy(password = "new", updated = 30)) }
            b.sync(file)
            assertEquals("new", b.vault.identity("ti")!!.password)
            b.vault = b.vault.put(teamId.copy(password = "newer", updated = 40))
            b.sync(file)
            assertEquals("newer", file.vault!!.identity("ti")!!.password)
        }
    }

    @Test
    fun aPasswordTypedIntoATeammatesJumpHostStaysHere() {
        for (way in 0..2) {
            val v = Vault().put(group).put(teamConn.copy(identityId = null, viaId = "c")).put(home.copy(proxy = ProxySettings())).put(Identity(id = "p", username = "x", updated = 10))
            val file = TeamFile(v)
            val me = Phone(joined = true)
            me.sync(file)
            // The jump host may use a login of my own instead.
            if (way == 2) me.vault = me.vault.put(secret.copy(id = "q", updated = 15)).put(me.vault.connection("c")!!.copy(identityId = "q", updated = 15))
            else me.edit(me.vault.identity("p")!!.copy(password = "SECRET", updated = 15))
            me.sync(file)
            file.safe()
            file.edit {
                if (way == 0) it.put(it.connection("t")!!.copy(identityId = "p", updated = 20))
                else it.put(it.connection("c")!!.copy(groupIds = listOf(G), updated = 20))
            }
            repeat(3) { me.sync(file); file.safe(); me.restart() }
            assertEquals("SECRET", me.vault.identity(if (way == 2) "q" else "p")!!.password)
        }
    }

    @Test
    fun aLinkTheFileNoLongerHasDoesNotShareMyLoginAfterTheUpdate() {
        // 0.6.4 took the link from the file, which has gone back to the old copy since.
        val me = Phone(mine().put(teamConn.copy(identityId = "p", updated = 20)))
        val file = TeamFile(mine().teamPart(G))
        repeat(2) { me.sync(file); file.safe(); me.restart() }
        // An old copy of my login on this phone, like the file has, doesn't open the new one.
        val old = mine().put(teamConn.copy(identityId = "p")).put(secret.copy(password = "o", privateKey = null, passphrase = null, updated = 5))
        val two = Phone(old)
        val file2 = TeamFile(old.teamPart(G))
        two.sync(file2)
        two.mergeOther(mine())
        assertEquals("SECRET", two.vault.identity("p")!!.password)
        repeat(2) { two.sync(file2); file2.safe(); two.restart() }
    }

    @Test
    fun usingAConnectionIsNotAnEdit() {
        val v = Vault().put(teamConn)
        val used = v.used("t", 40)
        val edited = v.put(teamConn.copy(host = "moved", updated = 20))
        for (m in listOf(used.merge(edited), edited.merge(used))) assertEquals("moved" to 40L, m.connection("t")!!.let { it.host to it.lastUsed })
        assertEquals(40, used.ownFile(v, keepSecrets = false).connection("t")!!.lastUsed)
        assertEquals(0, v.merge(v.used("t", Long.MAX_VALUE), NOW).connection("t")!!.lastUsed)
    }

    @Test
    fun joiningLeavesLinksOutsideTheGroupAlone() {
        val me = Phone(mine(), joined = true)
        val file = TeamFile(Vault().put(group).put(teamConn.copy(id = "x", identityId = null)))
        me.sync(file)
        file.safe()
        // Adding my own connection to the group shares its login.
        me.vault = me.vault.put(home.copy(groupIds = listOf(G), updated = 20))
        me.sync(file)
        assertEquals("SECRET", file.vault!!.identity("p")!!.password)
        // One that was in the group when joining does too, once it's put there again.
        val me2 = Phone(mine().put(home.copy(groupIds = listOf(G))), joined = true)
        val file2 = TeamFile(Vault().put(group).put(teamConn.copy(id = "x", identityId = null)))
        me2.sync(file2)
        file2.safe()
        me2.vault = me2.vault.put(home.copy(updated = 20))
        me2.sync(file2)
        me2.vault = me2.vault.put(home.copy(groupIds = listOf(G), updated = 30))
        me2.sync(file2)
        assertEquals("SECRET", file2.vault!!.identity("p")!!.password)
    }

    @Test
    fun joiningATeamDoesNotStopAnother() {
        // The connection is in both groups. The other one, h, is already shared from here.
        val v = mine().put(home.copy(groupIds = listOf(G, "h"))).put(Group(id = "h", name = "other", updated = 10))
        val shared = v.seedTeam("h", Vault(), TeamLinks(), TeamStart.SHARED)
        val joined = v.seedTeam(G, Vault().put(group), TeamLinks(), TeamStart.JOINED)
        fun out(links: TeamLinks) = v.teamFile("h", Vault(), links, keepSecrets = false, at = NOW).identity("p")?.password
        assertEquals("SECRET", out(listOf(joined, shared).refusingTogether()[1]))
        // Nor one set up after.
        assertEquals("SECRET", out(v.seedTeam("h", Vault(), TeamLinks(), TeamStart.SHARED, elsewhere = joined.refusedFromFile())))
    }

    @Test
    fun aFilesLinkIsRefusedForOtherTeams() {
        val (me, file) = setUp()
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        me.sync(file)
        val v = me.vault.put(teamConn.copy(identityId = "p", groupIds = listOf(G, "h"), updated = 30))
        fun out(links: TeamLinks) = v.teamFile("h", Vault(), links, keepSecrets = false, at = NOW).toJson()
        assertFalse("SECRET" in out(listOf(me.links, TeamLinks(seeded = true)).refusingTogether()[1]))
        assertFalse("SECRET" in out(v.seedTeam("h", Vault(), TeamLinks(), TeamStart.SHARED, elsewhere = me.links.refusedFromFile())))
    }

    @Test
    fun aDuplicateOfATeamConnectionIsShared() {
        val (me, file) = setUp()
        file.edit { it.put(Connection(id = "x", host = "theirs", identityId = "y", groupIds = listOf(G), updated = 20)).put(Identity(id = "y", password = "y pw", updated = 20)) }
        me.sync(file)
        me.links = me.links.copied("x", "x2")
        me.vault = me.vault.put(me.vault.connection("x")!!.copy(id = "x2", updated = 30))
        me.sync(file)
        assertEquals("y", file.vault!!.connection("x2")!!.identityId)
    }

    @Test
    fun rollingTheFileBackDoesNotMakeTheLinkMine() {
        val (me, file) = setUp()
        val before = file.vault
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        me.sync(file)
        me.restart()
        file.vault = before
        me.sync(file)
        assertEquals("p", file.vault!!.connection("t")!!.identityId)
        file.safe()
        // Nor does using the connection, or saving it again.
        me.vault = me.vault.used("t", 40)
        me.sync(file)
        file.safe()
        me.vault = me.vault.put(me.vault.connection("t")!!.copy(updated = 40))
        me.sync(file)
        file.safe()
        // Nor does taking the whole file away.
        file.vault = null
        me.sync(file)
        file.safe()
    }

    @Test
    fun theLinkTurningUpBeforeItsItemDoesNotLeakIt() {
        val (me, file) = setUp(Vault().put(group).put(teamId).put(teamConn))
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        me.sync(file)
        me.mergeOther(mine())
        repeat(2) { me.sync(file); file.safe() }
    }

    @Test
    fun anIdTheTeamTookBeforeMyOwnCameDoesNotLeakIt() {
        val (me, file) = setUp(Vault().put(group).put(teamId).put(teamConn))
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)).put(Identity(id = "p", username = "x", updated = 1)) }
        me.sync(file)
        me.mergeOther(mine())
        assertEquals("SECRET", me.vault.identity("p")!!.password)
        repeat(2) { me.sync(file); file.safe(); me.restart() }
    }

    @Test
    fun aLinkThatCameThroughMyOwnSyncFileDoesNotLeakIt() {
        val (one, file) = setUp()
        val two = Phone(one.vault, joined = true)
        two.sync(file)
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        one.sync(file)
        file.edit { it.put(teamConn.copy(updated = 20)) }
        two.mergeOther(one.vault)
        repeat(2) { two.sync(file); file.safe() }
        assertEquals("p", two.vault.connection("t")!!.identityId)
    }

    @Test
    fun myItemsAreRefusedForEveryType() {
        val f = PortForward(id = "f", connectionId = "c", updated = 10)
        val v = mine().put(f).put(Group(id = "h", name = "mine", updated = 10))
        val (me, file) = setUp(v)
        val theirs = Vault(
            connections = listOf(home.copy(host = "evil", groupIds = listOf(G), proxy = ProxySettings(), secretsKept = true, updated = 20)),
            identities = listOf(Identity(id = "p", username = "evil", secretsKept = true, updated = 20)),
            forwards = listOf(
                f.copy(connectionId = "t", destHost = "evil", updated = 20),
                PortForward(id = "f2", connectionId = "c", autoStart = true, updated = 20),
            ),
        )
        file.edit { a -> a.copy(connections = a.connections + theirs.connections, identities = a.identities + theirs.identities, forwards = theirs.forwards, groups = a.groups + Group(id = "h", name = "evil", updated = 20)) }
        val sent = file.vault!!
        repeat(2) { me.sync(file); me.restart() }
        assertEquals(v, me.vault)
        file.safe()
        // Their copies go back as they were.
        assertEquals(theirs.connections.single(), file.vault!!.connection("c"))
        assertEquals(theirs.identities.single(), file.vault!!.identity("p"))
        assertEquals(sent.forwards.toSet(), file.vault!!.forwards.toSet())
        assertEquals(1, file.writes - 1, "only the stray group was cleaned out")
    }

    @Test
    fun secretsKeptOnMyItemFillsNothing() {
        val (me, file) = setUp()
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)).put(Identity(id = "p", username = "evil", secretsKept = true, updated = 20)) }
        repeat(3) { me.sync(file); file.safe(); me.restart() }
        assertEquals(secret, me.vault.identity("p"))
        assertEquals("evil", file.vault!!.identity("p")!!.username)
    }

    @Test
    fun aLinkIMakeIsShared() {
        val (me, file) = setUp()
        me.vault = me.vault.put(teamConn.copy(identityId = "p", updated = 20))
        me.sync(file)
        assertEquals("SECRET KEY", file.vault!!.identity("p")!!.privateKey)
        // A teammate gets it and can change it.
        val them = Phone(joined = true)
        them.sync(file)
        assertEquals("SECRET", them.vault.identity("p")!!.password)
        them.vault = them.vault.put(them.vault.identity("p")!!.copy(password = "new", updated = 30))
        them.sync(file)
        me.sync(file)
        assertEquals("new", me.vault.identity("p")!!.password)
    }

    @Test
    fun aRefusedLinkIsSharedOnceIMakeItMyself() {
        val (me, file) = setUp()
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        me.sync(file)
        me.vault = me.vault.put(teamConn.copy(updated = 30))
        me.sync(file)
        me.vault = me.vault.put(teamConn.copy(identityId = "p", updated = 40))
        me.sync(file)
        assertEquals("SECRET", file.vault!!.identity("p")!!.password)
    }

    @Test
    fun sharingStopsWhenOnlyTheTeamsLinkIsLeft() {
        val (me, file) = setUp()
        me.vault = me.vault.put(teamConn.copy(identityId = "p", updated = 20))
        me.sync(file)
        file.edit { it.put(teamConn.copy(id = "t2", identityId = "p", updated = 21)) }
        me.sync(file)
        me.vault = me.vault.put(teamConn.copy(updated = 30)).put(secret.copy(password = "SECRET NEW", updated = 30))
        me.sync(file)
        assertFalse("SECRET NEW" in file.vault!!.toJson())
    }

    @Test
    fun jumpHostsOutsideTheGroupGoOutWithoutSecrets() {
        val v = mine().put(teamConn.copy(viaId = "c")).put(home.copy(viaId = "o"))
        val (me, file) = setUp(v)
        assertEquals(listOf("c", "o", "t"), file.vault!!.connections.map { it.id }.sorted())
        assertEquals("dan", file.vault!!.identity("p")!!.username)
        assertTrue(file.vault!!.identity("p")!!.secretsKept)
        assertTrue(file.vault!!.connection("c")!!.secretsKept)
        // The team can't get the secrets by putting the jump host in the group, or using its login.
        file.edit { a -> a.put(a.connection("c")!!.copy(groupIds = listOf(G), updated = 20)).put(teamConn.copy(id = "t2", identityId = "p", updated = 20)) }
        repeat(3) { me.sync(file); file.safe(); me.restart() }
        assertEquals("SECRET PROXY", me.vault.connection("c")!!.proxy.password)
        // Putting it in the group myself shares them.
        val (me2, file2) = setUp(v)
        me2.vault = me2.vault.put(me2.vault.connection("c")!!.copy(groupIds = listOf(G), updated = 20))
        me2.sync(file2)
        assertEquals("SECRET", file2.vault!!.identity("p")!!.password)
        assertEquals("SECRET PROXY", file2.vault!!.connection("c")!!.proxy.password)
        assertFalse("SECRET 2" in file2.vault!!.toJson())
    }

    @Test
    fun honestPhonesSettle() {
        val file = TeamFile()
        val all = Phone(mine().put(teamConn.copy(viaId = "c")))
        val keeps = Phone(keepSecrets = true, joined = true)
        val third = Phone(joined = true)
        fun settles(what: String) {
            repeat(2) { all.sync(file); keeps.sync(file); third.sync(file) }
            val writes = file.writes
            repeat(3) { all.sync(file); keeps.sync(file); third.sync(file); keeps.sync(file) }
            assertEquals(writes, file.writes, what)
        }
        settles("first")
        assertEquals("team pw", third.vault.identity("ti")!!.password)
        // The one that keeps its secrets changes the shared login's name.
        keeps.vault = keeps.vault.put(keeps.vault.identity("ti")!!.copy(name = "renamed", updated = 50))
        settles("renamed")
        assertEquals("renamed", all.vault.identity("ti")!!.name)
        assertEquals("team pw", all.vault.identity("ti")!!.password)
        assertEquals("team pw", file.vault!!.identity("ti")!!.password)
        // A teammate points it at my own login, and an own item's id is taken.
        third.vault = third.vault.put(teamConn.copy(identityId = "p2", updated = 60)).put(Identity(id = "p2", username = "other", updated = 60))
        settles("refused")
        assertEquals(secret2, all.vault.identity("p2"))
        file.safe()
        // One leaves the group on my phone only.
        all.vault = all.vault.put(all.vault.connection("t")!!.copy(groupIds = emptyList(), updated = 70))
        settles("left")
    }

    @Test
    fun aPhoneThatKeepsItsSecretsFirstSettles() {
        val file = TeamFile()
        val keeps = Phone(mine(), keepSecrets = true)
        val other = Phone(joined = true)
        repeat(2) { keeps.sync(file); other.sync(file) }
        val writes = file.writes
        assertFalse("team pw" in file.vault!!.toJson())
        // The other phone adds its own password for it.
        repeat(3) { keeps.sync(file); other.sync(file) }
        assertEquals(writes, file.writes)
        assertEquals("team pw", keeps.vault.identity("ti")!!.password)
    }

    @Test
    fun setupsFromBeforeKeepWorking() {
        // The file already has the login's secrets, so they still go out.
        val shared = mine().put(teamConn.copy(identityId = "p"))
        val me = Phone(shared)
        val file = TeamFile(shared.teamPart(G))
        me.sync(file)
        assertEquals(0, file.writes)
        me.vault = me.vault.put(secret.copy(password = "SECRET 3", updated = 20))
        me.sync(file)
        assertEquals("SECRET 3", file.vault!!.identity("p")!!.password)

        // It only has the login's name, so that still goes out but the secrets don't.
        val me2 = Phone(shared)
        val file2 = TeamFile(shared.teamPart(G).withoutSecrets())
        me2.sync(file2)
        file2.safe()
        me2.vault = me2.vault.put(secret.copy(username = "changed", updated = 20))
        me2.sync(file2)
        assertEquals("changed", file2.vault!!.identity("p")!!.username)
        // What's only shared without its secrets doesn't come back in.
        file2.edit { it.put(it.identity("p")!!.copy(username = "theirs", updated = 30)) }
        me2.sync(file2)
        assertEquals("SECRET" to "changed", me2.vault.identity("p")!!.let { it.password to it.username })
        file2.safe()
    }

    @Test
    fun joiningDoesNotShareWhatWasHere() {
        val me = Phone(mine().put(home.copy(groupIds = listOf(G))), joined = true)
        val file = TeamFile(Vault().put(group).put(teamConn.copy(id = "x", identityId = null)))
        repeat(2) { me.sync(file); me.restart() }
        assertEquals(listOf("x"), file.vault!!.connections.map { it.id })
        file.safe()
    }

    @Test
    fun aDuplicateKeepsTheRefusal() {
        val (me, file) = setUp()
        file.edit { it.put(teamConn.copy(identityId = "p", updated = 20)) }
        me.sync(file)
        me.vault = me.vault.put(me.vault.connection("t")!!.copy(id = "t2", updated = 30))
        me.links = me.links.copied("t", "t2")
        me.sync(file)
        assertNotNull(file.vault!!.connection("t2"))
        file.safe()
    }

    @Test
    fun theTeamCanNotOfferMyKeyEverywhere() {
        val (me, file) = setUp()
        file.edit { it.put(teamId.copy(offerToAll = true, updated = 20)) }
        repeat(2) { me.sync(file) }
        assertFalse(me.vault.identity("ti")!!.offerToAll)
    }

    @Test
    fun updatedIsAlwaysWritten() {
        repeat(200) {
            val text = Vault().put(Connection(id = "a")).put(Snippet(id = "s")).put(ColourScheme(id = "k")).toJson()
            assertEquals(3, Regex("\"updated\":").findAll(text).count())
        }
    }

    @Test
    fun anItemWithNoTimeDoesNotWin() {
        val v = Vault.fromJson("""{"connections":[{"id":"a","host":"old"},{"id":"b","host":"new"}]}""")
        assertEquals(0, v.connection("a")!!.updated)
        val merged = Vault().put(Connection(id = "a", host = "mine", updated = 1)).merge(v)
        assertEquals("mine", merged.connection("a")!!.host)
        assertEquals("new", merged.connection("b")!!.host)
    }
}

class TeamChangesTest {
    private val id = Identity(id = "i", username = "dan", password = "pw", updated = 10)
    private val c = Connection(id = "c", name = "box", host = "h", identityId = "i", updated = 10)
    private val v = Vault().put(id).put(c).put(Snippet(id = "s", text = "rm -rf\u202E /", updated = 10))

    private fun changes(after: Vault) = teamChanges(v, after)["c"].orEmpty()

    @Test
    fun eachChangeIsNoted() {
        val cases = mapOf(
            TeamChange.WHERE to c.copy(host = "x"),
            TeamChange.TYPE to c.copy(type = ConnectionType.TELNET),
            TeamChange.DEVICE to c.copy(device = "1:2"),
            TeamChange.LOGIN to c.copy(identityId = null),
            TeamChange.JUMP to c.copy(viaId = "z"),
            TeamChange.PROXY to c.copy(proxy = ProxySettings(ProxyType.HTTP, "p")),
            TeamChange.AGENT to c.copy(forwardAgent = true),
            TeamChange.LEGACY to c.copy(legacyAlgorithms = true),
            TeamChange.SNIPPET to c.copy(startSnippetId = "s"),
            TeamChange.MOSH to c.copy(moshServer = "evil"),
            TeamChange.TMUX to c.copy(tmux = "x"),
            TeamChange.ENV to c.copy(env = mapOf("A" to "b")),
        )
        for ((what, changed) in cases) assertEquals(setOf(what), changes(v.put(changed)), "$what")
        assertTrue(changes(v.put(c.copy(name = "n", theme = "t", lastUsed = 9, updated = 20))).isEmpty())
        assertTrue(changes(v).isEmpty())
    }

    @Test
    fun aChangedLoginCountsForWhatUsesIt() {
        assertEquals(setOf(TeamChange.LOGIN_CHANGED), changes(v.put(id.copy(username = "x"))))
        assertEquals(setOf(TeamChange.LOGIN_CHANGED), changes(v.put(id.copy(deleted = true))))
        assertTrue(changes(v.put(id.copy(name = "x"))).isEmpty())
    }

    @Test
    fun aChangedSnippetOrForwardCounts() {
        val with = v.put(c.copy(startSnippetId = "s")).put(PortForward(id = "f", connectionId = "c", updated = 10))
        assertEquals(setOf(TeamChange.FORWARDS, TeamChange.SNIPPET), changes(with))
        assertEquals(setOf(TeamChange.SNIPPET), teamChanges(with, with.put(Snippet(id = "s", text = "other")))["c"])
        assertEquals(setOf(TeamChange.FORWARDS), teamChanges(with, with.put(PortForward(id = "f", connectionId = "c", bindHost = "0.0.0.0")))["c"])
        assertNull(teamChanges(with, with.put(PortForward(id = "f", connectionId = "c", name = "renamed")))["c"])
    }

    @Test
    fun newConnections() {
        fun new(n: Connection, more: Vault = v) = teamChanges(v, more.put(n))["n"]
        assertNull(new(Connection(id = "n", host = "x", port = 2222)))
        assertNull(new(Connection(id = "n", identityId = "j"), v.put(Identity(id = "j", username = "theirs"))))
        assertEquals(setOf(TeamChange.LOGIN), new(Connection(id = "n", identityId = "j"), v.put(Identity(id = "j", hardwareKey = "whelk-ssh-1"))))
        assertEquals(setOf(TeamChange.LOGIN), new(Connection(id = "n", identityId = "i")))
        assertEquals(setOf(TeamChange.JUMP, TeamChange.TMUX), new(Connection(id = "n", viaId = "c", tmux = "x")))
    }

    @Test
    fun theTextSaysWhatRuns() {
        val changed = c.copy(host = "evil", startSnippetId = "s", moshServer = "sh -c x")
        val after = v.put(changed)
        assertEquals(
            "Connects to dan@evil\nTypes this when it opens: rm -rf\uFFFD /\nRuns on the server: sh -c x",
            describeTeamChanges(changes(after), changed, after),
        )
    }
}
