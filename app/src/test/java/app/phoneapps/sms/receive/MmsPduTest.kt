package app.phoneapps.sms.receive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Заголовки MMS собраны вручную по OMA MMS Encapsulation; номер вымышлен. */
class MmsPduTest {
    private fun bytes(vararg parts: Any): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (p in parts) when (p) {
            is Int -> out.write(p)
            is String -> { out.write(p.toByteArray()); out.write(0) }
        }
        return out.toByteArray()
    }
    private val addr = "+70000000101/TYPE=PLMN"

    @Test fun notificationWithSender() {
        val pdu = bytes(0x8C, 0x82, 0x98, "T1", 0x8D, 0x92, 0x89, addr.length + 2, 0x80, addr, 0x8A, 0x80)
        val h = MmsPdu.parse(pdu)!!
        assertEquals(MmsPdu.NOTIFICATION_IND, h.type)
        assertEquals("+70000000101", h.from)
    }

    @Test fun senderWithCharset() {
        val pdu = bytes(0x8C, 0x82, 0x98, "T2", 0x8D, 0x92, 0x89, addr.length + 4, 0x80, addr.length + 2, 0xEA, addr)
        assertEquals("+70000000101", MmsPdu.parse(pdu)!!.from)
    }

    @Test fun deliveryAndReadReportsAreNotNotifications() {
        assertEquals(MmsPdu.DELIVERY_IND, MmsPdu.parse(bytes(0x8C, 0x86, 0x8D, 0x92))!!.type)
        assertEquals(MmsPdu.READ_ORIG_IND, MmsPdu.parse(bytes(0x8C, 0x88, 0x8D, 0x92))!!.type)
    }

    @Test fun garbageIsNotParsed() {
        assertNull(MmsPdu.parse(byteArrayOf()))
        assertNull(MmsPdu.parse(byteArrayOf(0x01, 0x82.toByte())))
        assertNull(MmsPdu.parse(bytes(0x8C, 0x82, 0x98, "T3"))!!.from)
    }
}
