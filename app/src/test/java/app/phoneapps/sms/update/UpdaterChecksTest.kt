package app.phoneapps.sms.update

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class UpdaterChecksTest {
    @Test fun sameKeyAccepted() = assertTrue(Updater.signerAccepted(setOf("a"), setOf("a"), null))

    @Test fun rotatedKeyWithHistoryAccepted() = assertTrue(Updater.signerAccepted(setOf("a"), setOf("b"), setOf("a", "b")))

    @Test fun foreignKeyRefused() {
        assertFalse(Updater.signerAccepted(setOf("a"), setOf("b"), setOf("b")))
        assertFalse(Updater.signerAccepted(setOf("a"), setOf("b"), null))
    }

    @Test fun severalSignersRefused() = assertFalse(Updater.signerAccepted(setOf("a"), setOf("b", "c"), setOf("a", "b")))

    @Test fun readLimitedKeepsSmallInput() {
        val data = ByteArray(1000) { it.toByte() }
        assertArrayEquals(data, Updater.readLimited(ByteArrayInputStream(data), 1000))
    }

    @Test(expected = IllegalStateException::class) fun readLimitedRefusesBigInput() {
        Updater.readLimited(ByteArrayInputStream(ByteArray(1001)), 1000)
    }

    private val entry = org.json.JSONObject("""{"file":"common","abis":{"arm64-v8a":{"file":"v8"},"armeabi-v7a":{"file":"v7"}}}""")
    private fun file(e: org.json.JSONObject, vararg abis: String) = Updater.apkFor(e, abis.toList()).getString("file")

    @Test fun apkMatchesProcessor() {
        assertEquals("v8", file(entry, "arm64-v8a", "armeabi-v7a", "armeabi"))
        assertEquals("v8", file(entry, "arm64-v8a"))
        assertEquals("v7", file(entry, "armeabi-v7a", "armeabi"))
        assertEquals("common", file(entry, "x86_64", "x86"))
    }

    @Test fun oldManifestHasOneFile() = assertEquals("one", file(org.json.JSONObject("""{"file":"one"}"""), "arm64-v8a"))
}
