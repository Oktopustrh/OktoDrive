package no.oktodrive.app

/** A delayed name lookup must also refresh the label after the final voice packet. */
internal class LastSpeakerName {
    private var clientId = -1
    private var presence = ""
    private var name = ""

    fun update(id: Int, identity: String, resolved: String): String {
        if (id != clientId || identity != presence) name = ""
        if (resolved.isNotBlank() && (!resolved.startsWith("Klient ") || name.isBlank())) name = resolved
        clientId = id
        presence = identity
        return name
    }

    fun clear() {
        clientId = -1
        presence = ""
        name = ""
    }
}
