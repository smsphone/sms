package app.phoneapps.sms.update

import org.junit.Assert.assertArrayEquals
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
}
