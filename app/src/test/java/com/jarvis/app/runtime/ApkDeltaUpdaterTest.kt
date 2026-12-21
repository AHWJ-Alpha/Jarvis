package com.jarvis.app.runtime

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ApkDeltaUpdaterTest {

    @Test
    fun comparesSemverVersionsCorrectly() {
        assertTrue(ApkDeltaUpdater.compareSemver("v0.0.20", "0.0.19") > 0)
        assertTrue(ApkDeltaUpdater.compareSemver("0.1.0", "v0.0.99") > 0)
        assertEquals(0, ApkDeltaUpdater.compareSemver("v0.0.19", "0.0.19"))
        assertTrue(ApkDeltaUpdater.compareSemver("0.0.18", "0.0.19") < 0)
    }

    @Test
    fun enforcesDailyPromptAndNextDayRePromptAfterSkip() {
        // Newer version, not prompted or skipped today -> prompt!
        assertTrue(
            ApkDeltaUpdater.shouldPromptUpdateToday(
                latestVersion = "0.0.20",
                currentVersion = "0.0.19",
                lastPromptDate = "2026-12-20",
                skippedDate = "",
                todayDate = "2026-12-21"
            )
        )
        // Skipped today -> do NOT prompt today
        assertFalse(
            ApkDeltaUpdater.shouldPromptUpdateToday(
                latestVersion = "0.0.20",
                currentVersion = "0.0.19",
                lastPromptDate = "2026-12-21",
                skippedDate = "2026-12-21",
                todayDate = "2026-12-21"
            )
        )
        // Next day after skip -> prompt again!
        assertTrue(
            ApkDeltaUpdater.shouldPromptUpdateToday(
                latestVersion = "0.0.20",
                currentVersion = "0.0.19",
                lastPromptDate = "2026-12-21",
                skippedDate = "2026-12-21",
                todayDate = "2026-12-22"
            )
        )
        // Already up to date -> never prompt
        assertFalse(
            ApkDeltaUpdater.shouldPromptUpdateToday(
                latestVersion = "0.0.19",
                currentVersion = "0.0.19",
                lastPromptDate = "",
                skippedDate = "",
                todayDate = "2026-12-22"
            )
        )
    }

    @Test
    fun prefersMatchingDeltaPatchOverFullApkAsset() {
        val assets = JSONArray()
            .put(
                JSONObject()
                    .put("name", "app-debug.apk")
                    .put("browser_download_url", "https://example.com/app-debug.apk")
                    .put("size", 250_000_000L)
                    .put("digest", "sha256:fullhash")
            )
            .put(
                JSONObject()
                    .put("name", "jarvis-delta-0.0.19-to-0.0.20.jpatch")
                    .put("browser_download_url", "https://example.com/delta.jpatch")
                    .put("size", 3_200_000L)
            )

        val deltaPick = ApkDeltaUpdater.pickBestReleaseAsset(assets, "0.0.19", "0.0.20")
        assertNotNull(deltaPick)
        assertEquals("delta", deltaPick!!.mode)
        assertEquals("https://example.com/delta.jpatch", deltaPick.downloadUrl)
        assertEquals(250_000_000L, deltaPick.fullApkSizeBytes)

        val fallbackPick = ApkDeltaUpdater.pickBestReleaseAsset(assets, "0.0.17", "0.0.20")
        assertNotNull(fallbackPick)
        assertEquals("full", fallbackPick!!.mode)
        assertEquals("https://example.com/app-debug.apk", fallbackPick.downloadUrl)
        assertEquals("fullhash", fallbackPick.expectedSha256)
    }

    @Test
    fun appliesZipDeltaPatchToReconstructTargetApkEntries() {
        val tmpDir = Files.createTempDirectory("jarvis-updater-test-").toFile()
        try {
            val oldApk = File(tmpDir, "old.apk")
            val patchFile = File(tmpDir, "delta.jpatch")
            val outApk = File(tmpDir, "out.apk")

            ZipOutputStream(FileOutputStream(oldApk)).use { zos ->
                zos.putNextEntry(ZipEntry("assets/big.bin"))
                zos.write("UNCHANGED_LARGE_CONTENT".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write("OLD_DEX".toByteArray())
                zos.closeEntry()
            }

            val manifest = JSONObject()
                .put("format", "JRVDLT01")
                .put("fromVersion", "0.0.19")
                .put("toVersion", "0.0.20")
                .put("keepEntries", JSONArray().put(JSONObject().put("name", "assets/big.bin").put("method", ZipEntry.DEFLATED)))
                .put(
                    "changedEntries",
                    JSONArray()
                        .put(JSONObject().put("name", "classes.dex").put("method", ZipEntry.DEFLATED))
                        .put(JSONObject().put("name", "assets/added.txt").put("method", ZipEntry.DEFLATED))
                )

            ZipOutputStream(FileOutputStream(patchFile)).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifest.toString().toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("payload/classes.dex"))
                zos.write("NEW_DEX_V20".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("payload/assets/added.txt"))
                zos.write("HELLO_V20".toByteArray())
                zos.closeEntry()
            }

            val sha = ApkDeltaUpdater.applyZipDeltaPatch(oldApk, patchFile, outApk)
            assertTrue(sha.length == 64)
            assertTrue(outApk.isFile)

            ZipFile(outApk).use { zf ->
                assertEquals("UNCHANGED_LARGE_CONTENT", zf.getInputStream(zf.getEntry("assets/big.bin")).readBytes().toString(Charsets.UTF_8))
                assertEquals("NEW_DEX_V20", zf.getInputStream(zf.getEntry("classes.dex")).readBytes().toString(Charsets.UTF_8))
                assertEquals("HELLO_V20", zf.getInputStream(zf.getEntry("assets/added.txt")).readBytes().toString(Charsets.UTF_8))
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
