package no.oktodrive.app

internal data class VersionNotes(val code: Long, val name: String, val notes: String)

internal object ReleaseNotes {
    fun format(installed: Long, available: Long, latest: String, history: List<VersionNotes>): String {
        val entries = history.filter { it.code > installed && it.code <= available && it.notes.isNotBlank() }
            .distinctBy { it.code }.sortedByDescending { it.code }.take(5)
        if (entries.isEmpty()) return clean(latest).ifBlank { "Endringsbeskrivelse mangler for denne utgaven." }
        return entries.joinToString("\n\n") { "${it.name.take(30)}\n${clean(it.notes)}" }
    }
    private fun clean(text: String) = text.replace(Regex("[\\p{Cc}&&[^\\n\\t]]"), "").trim().take(1200)
}
