package dev.connectx.app.connectivity

import dev.connectx.strategy.api.ExternalTlsEvidenceAbiFamily
import dev.connectx.strategy.api.ExternalTlsEvidenceDeviceClass
import dev.connectx.strategy.api.ExternalTlsEvidenceEnvironment
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ProbeBuildTest {
    private val environment = ExternalTlsEvidenceEnvironment(
        ExternalTlsEvidenceDeviceClass.PHYSICAL, 35, ExternalTlsEvidenceAbiFamily.ARM64,
    )

    @Test fun ignoresMalformedBuildIdentity() {
        val invalid = ProbeBuild("example.org\nssid=secret", "0".repeat(64), environment)
        val text = ConnectivityReport(emptyList(), build = invalid).redactedText()
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("example.org"))
        assertTrue(text.contains("source_commit=-\napk_sha256=-\n"))
    }

    @Test fun stableDigestAndBoundedExport() {
        val file = File.createTempFile("connectx", ".apk")
        val hash = try {
            file.writeText("abc")
            ProbeBuild.sha256(file)
        } finally {
            file.delete()
        }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hash)
        val report = ConnectivityReport(
            ProbeStage.entries.map { ProbeStep(it, ProbeOutcome.PASSED, 1L) },
            204, ProbeNetwork.WIFI, ProbeBuild("a".repeat(40), hash, environment),
        )
        assertEquals(
            javaClass.getResourceAsStream("/connectivity-report.txt")!!.bufferedReader().use { it.readText() }.trimEnd(),
            report.redactedText(),
        )
    }
}
