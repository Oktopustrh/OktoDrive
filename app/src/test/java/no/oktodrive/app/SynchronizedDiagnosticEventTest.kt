package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class SynchronizedDiagnosticEventTest {
    @Test fun protocolRejectsMalformedAndOutOfRangeMessages() {
        val event = DiagnosticPeerRequest(
            "123e4567-e89b-12d3-a456-426614174000", 1700000000000L, 12)
        val encoded = DiagnosticPeerProtocol.request(event)
        assertEquals(event, (DiagnosticPeerProtocol.parse(encoded) as DiagnosticPeerMessage.Request).event)
        assertTrue(DiagnosticPeerProtocol.parse(DiagnosticPeerProtocol.ack(event.id)) is DiagnosticPeerMessage.Ack)
        assertNull(DiagnosticPeerProtocol.parse(encoded + "|unexpected"))
        assertNull(DiagnosticPeerProtocol.parse(encoded.replace("1700000000000", "-1")))
        assertNull(DiagnosticPeerProtocol.parse(encoded.replace(event.id, "payload")))
    }

    @Test fun zeroOneFourAndFivePeersCompleteWithoutWaitingForFive() {
        listOf(0, 1, 4, 5).forEach { count ->
            val coordinator = DiagnosticPeerCoordinator(timeoutMs = 5000)
            coordinator.begin("$count", 7, 100)
            repeat(count) { assertTrue(coordinator.acknowledge("$count", it, 7, 101L + it)) }
            assertEquals(count, coordinator.finish("$count", 5100).size)
        }
    }

    @Test fun onlyFirstFiveDistinctSameChannelPeersAreSelected() {
        val coordinator = DiagnosticPeerCoordinator(timeoutMs = 5000)
        coordinator.begin("event", 7, 100)
        assertFalse(coordinator.acknowledge("event", 1, 8, 101))
        assertTrue(coordinator.acknowledge("event", 1, 7, 102))
        repeat(5) { assertEquals(it < 4, coordinator.acknowledge("event", it + 2, 7, 200L + it)) }
        assertFalse(coordinator.acknowledge("event", 1, 7, 300))
        assertEquals(listOf(1, 2, 3, 4, 5), coordinator.finish("event", 5100))
    }

    @Test fun timeoutRejectsLateAcknowledgmentsAfterNetworkFailure() {
        val coordinator = DiagnosticPeerCoordinator(timeoutMs = 50)
        coordinator.begin("event", 1, 1000)
        assertFalse(coordinator.acknowledge("event", 2, 1, 1051))
        assertTrue(coordinator.finish("event", 1051).isEmpty())
    }

    @Test fun disabledCollectorNeverBecomesAReceiver() {
        assertFalse(DiagnosticUploadPolicy.enabled(false, true, true))
        assertFalse(DiagnosticUploadPolicy.eligibleReceiver(false, true))
    }

    @Test fun legacyEnrollmentWithoutExplicitConsentRemainsSupported() {
        assertTrue(DiagnosticUploadPolicy.enabled(null, true, true))
        assertFalse(DiagnosticUploadPolicy.enabled(null, true, false))
        assertFalse(DiagnosticUploadPolicy.enabled(null, false, true))
        assertTrue(DiagnosticUploadPolicy.eligibleReceiver(true, true))
    }

    @Test fun localIssueFilesAreBoundedByCountAndBytes() {
        val directory = java.nio.file.Files.createTempDirectory("oktodrive-diagnostics").toFile()
        try {
            val files = (1..4).map {
                val file = java.io.File(directory, "$it.log")
                file.writeBytes(ByteArray(10) { it.toByte() })
                file.setLastModified(1000L + it)
                file
            }
            DiagnosticIssueRetention.prune(files, 2, 10)
            assertTrue(files[3].exists())
            assertFalse(files[2].exists())
            assertFalse(files[1].exists())
            assertFalse(files[0].exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
