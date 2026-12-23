package com.rm.whelk.core

/** Something a team's file changed that's worth asking about before connecting. */
enum class TeamChange {
    WHERE, TYPE, DEVICE, LOGIN, LOGIN_CHANGED, JUMP, PROXY, AGENT, LEGACY, SNIPPET, MOSH, TMUX, ENV, FORWARDS,
}

/**
 * What a team merge from [before] to [after] changed on each connection, by id: where it goes, how
 * it logs in, and what it runs or lets through. A new connection counts for anything it sets, and
 * for using a login or jump host that was already here.
 */
fun teamChanges(before: Vault, after: Vault): Map<String, Set<TeamChange>> {
    val forwardsBefore = before.liveForwards().groupBy { it.connectionId }
    val forwardsAfter = after.liveForwards().groupBy { it.connectionId }
    val out = LinkedHashMap<String, Set<TeamChange>>()
    for (c in after.liveConnections()) {
        val existed = before.connection(c.id)
        val had = existed ?: Connection(id = c.id, host = c.host, port = c.port)
        val login = after.identity(c.identityId)
        val loginBefore = before.identity(c.identityId)
        val changes = buildSet {
            fun add(what: TeamChange, changed: Boolean) { if (changed) add(what) }
            add(TeamChange.WHERE, c.host != had.host || c.port != had.port)
            add(TeamChange.TYPE, c.type != had.type)
            add(TeamChange.DEVICE, c.device != had.device)
            if (existed != null) {
                add(TeamChange.LOGIN, c.identityId != had.identityId)
                add(TeamChange.JUMP, c.viaId != had.viaId)
            } else {
                add(TeamChange.LOGIN, before.identities.any { it.id == c.identityId } || login?.hardwareKey != null)
                add(TeamChange.JUMP, before.connections.any { it.id == c.viaId })
            }
            add(TeamChange.LOGIN_CHANGED, loginBefore != null && login?.login() != loginBefore.login())
            add(TeamChange.PROXY, c.proxy != had.proxy)
            add(TeamChange.AGENT, c.forwardAgent && !had.forwardAgent)
            add(TeamChange.LEGACY, c.legacyAlgorithms && !had.legacyAlgorithms)
            add(TeamChange.SNIPPET, c.startSnippetId != null &&
                (c.startSnippetId != had.startSnippetId || after.snippet(c.startSnippetId).typed() != before.snippet(c.startSnippetId).typed()))
            add(TeamChange.MOSH, c.moshServer != had.moshServer)
            add(TeamChange.TMUX, c.tmux != had.tmux)
            add(TeamChange.ENV, c.env != had.env)
            val known = forwardsBefore[c.id].orEmpty().associate { it.id to it.does() }
            add(TeamChange.FORWARDS, forwardsAfter[c.id].orEmpty().any { it.does() != known[it.id] })
        }
        if (changes.isNotEmpty()) out[c.id] = changes
    }
    return out
}

private fun Identity.login() = listOf(username, password, privateKey, publicKey, passphrase, certificate, hardwareKey)
private fun Snippet?.typed() = this?.let { it.text to it.enter }
/** What the forward does, without its name and times. A new object to compare, so every field of it counts. */
private fun PortForward.does() = copy(name = "", updated = 0)

/** What [changes] mean for [c] as it is now, a line each, to show before connecting. */
fun describeTeamChanges(changes: Set<TeamChange>, c: Connection, vault: Vault): String {
    val login = vault.identity(c.identityId)
    val lines = mutableListOf<String>()
    if (c.type.hasHost) {
        val user = login?.username.orEmpty()
        lines += "Connects to " + (if (user.isEmpty()) "" else "$user@") + c.host + if (c.port != c.type.defaultPort) ":${c.port}" else ""
    } else if (c.type != ConnectionType.LOCAL) {
        lines += "Connects to " + c.deviceName.ifEmpty { c.device.ifEmpty { "the first adapter" } }
    }
    for (change in TeamChange.entries) if (change in changes) when (change) {
        TeamChange.WHERE, TeamChange.DEVICE -> {}
        TeamChange.TYPE -> lines += "Type: ${c.type.label}"
        TeamChange.LOGIN -> lines += if (login == null) "No saved login" else "Uses your saved login ${login.title()}"
        TeamChange.LOGIN_CHANGED -> lines += if (login == null) "Its login was removed" else "The login ${login.title()} was changed"
        TeamChange.JUMP -> lines += vault.connection(c.viaId)?.let { "Goes through ${it.title(vault)}" } ?: "No jump host"
        TeamChange.PROXY -> lines += if (c.proxy.type == ProxyType.NONE) "No proxy" else "Goes through the proxy ${c.proxy.host}:${c.proxy.port}"
        TeamChange.AGENT -> if (c.forwardAgent) lines += "Lets the server use this phone's keys"
        TeamChange.LEGACY -> if (c.legacyAlgorithms) lines += "Allows old, weak algorithms"
        TeamChange.SNIPPET -> vault.snippet(c.startSnippetId)?.let { lines += "Types this when it opens: ${it.text}" }
        TeamChange.MOSH -> lines += c.moshServer?.let { "Runs on the server: $it" } ?: "Runs the usual mosh-server"
        TeamChange.TMUX -> lines += c.tmux?.let { "Opens the tmux session $it" } ?: "No tmux session"
        TeamChange.ENV -> lines += if (c.env.isEmpty()) "Sends no variables" else "Sends " + c.env.entries.joinToString(", ") { "${it.key}=${it.value}" }
        TeamChange.FORWARDS -> for (f in vault.liveForwards()) if (f.connectionId == c.id) {
            lines += "Port forward: ${f.describe()}, listening on ${f.bindHost.ifEmpty { "every address" }}" + if (f.autoStart) ", starts by itself" else ""
        }
    }
    // Characters that don't show, or that turn the text round, could hide part of a command.
    return lines.joinToString("\n").replace(Regex("[\\p{Cc}\\p{Cf}&&[^\\n]]"), "\uFFFD")
}
