package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class ReleaseNotesTest {
    @Test fun skippedUpdatesIncludeOnlyNewVersionsInDescendingOrder() {
        val history = listOf(VersionNotes(26, "26", "TX"), VersionNotes(27, "27", "Krasj"),
            VersionNotes(28, "28", "Tilkobling"), VersionNotes(28, "28", "duplicate"), VersionNotes(29, "29", "future"))
        val result = ReleaseNotes.format(26, 28, "Tilkobling", history)
        assertEquals("28\nTilkobling\n\n27\nKrasj", result)
    }
    @Test fun missingHistoryUsesLatestNotesWithVisibleMissingTextFallback() {
        assertEquals("Forbedret tilkobling", ReleaseNotes.format(1, 2, "Forbedret tilkobling", emptyList()))
        assertTrue(ReleaseNotes.format(1, 2, "", emptyList()).contains("mangler"))
    }
    @Test fun notesArePlainBoundedTextWithLineBreaksPreserved() {
        val result = ReleaseNotes.format(1, 2, "A\u0000\nB" + "x".repeat(2000), emptyList())
        assertTrue(result.startsWith("A\nB"))
        assertTrue(result.length <= 1200)
    }
}
