package dev.connectx.app.connectivity

import android.content.Context
import dev.connectx.app.BuildConfig
import dev.connectx.app.evidence.currentAndroidEvidenceEnvironment
import dev.connectx.strategy.api.ExternalTlsEvidenceEnvironment
import java.io.File
import java.security.MessageDigest

/** The APK digest identifies the installed bytes, including their signature. */
internal class ProbeBuild(
    source: String,
    digest: String?,
    val environment: ExternalTlsEvidenceEnvironment,
) {
    val sourceCommit = source.takeIf { it.isDigest(40) }
    val apkSha256 = digest?.takeIf { it.isDigest(64) }

    private fun String.isDigest(size: Int) =
        length == size && any { it != '0' } && all { it in '0'..'9' || it in 'a'..'f' }

    companion object {
        /** Called on the probe worker after transport teardown, outside stage timings. */
        fun read(context: Context): ProbeBuild {
            val info = context.applicationInfo
            val digest = runCatching {
                // A base split is not a digest of the entire installed application.
                if (!info.splitSourceDirs.isNullOrEmpty()) null else sha256(File(info.sourceDir))
            }.getOrNull()
            return ProbeBuild(BuildConfig.SOURCE_COMMIT, digest, currentAndroidEvidenceEnvironment(null))
        }

        internal fun sha256(file: File): String {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            return hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
