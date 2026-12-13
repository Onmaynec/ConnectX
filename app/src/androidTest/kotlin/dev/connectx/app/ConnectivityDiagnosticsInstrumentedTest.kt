package dev.connectx.app

import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.connectx.app.connectivity.AndroidProbeTransport
import dev.connectx.app.connectivity.ConnectivityProbe
import dev.connectx.app.connectivity.NetworkSnapshot
import dev.connectx.app.connectivity.ProbeBuild
import dev.connectx.app.connectivity.ProbeFailure
import dev.connectx.app.connectivity.ProbeOutcome
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectivityDiagnosticsInstrumentedTest {
    @Test
    fun exportUsesInstalledApkAndOnlyCoarseEnvironment() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val build = ProbeBuild.read(context)
        assertTrue(build.apkSha256?.matches(Regex("[0-9a-f]{64}")) == true)
        assertEquals(BuildConfig.SOURCE_COMMIT.takeUnless { it == "-" }, build.sourceCommit)
        val report = ConnectivityProbe({ error("invalid target") }).run("localhost").copy(build = build)
        val text = report.redactedText()
        assertTrue(text.contains("apk_sha256=${build.apkSha256}"))
        assertTrue(text.contains("android_api=${android.os.Build.VERSION.SDK_INT}"))
        assertFalse(text.contains("localhost"))
        assertFalse(text.contains(context.applicationInfo.sourceDir))
    }

    @Test
    fun androidNetworkSnapshotAndUnsafeTargetsRequireNoExternalTraffic() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val snapshot = NetworkSnapshot.read(manager)
        assertTrue(listOf(snapshot.transport, snapshot.internet, snapshot.validated, snapshot.metered, snapshot.defaultRoute).all { it.isNotBlank() })
        for (host in listOf("127.0.0.1", "127.1", "１２７.０.０.１", "localhost", "https://example.org")) {
            var opened = false
            val result = ConnectivityProbe({ opened = true; AndroidProbeTransport(manager) }).run(host)
            assertFalse(opened)
            assertEquals(ProbeFailure.INVALID_HOST, result.steps.first().failure)
            assertTrue(result.steps.drop(1).all { it.outcome == ProbeOutcome.NOT_RUN })
            assertFalse(result.redactedText().contains(host))
        }
    }
}
