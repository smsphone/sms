package app.phoneapps.sms.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrgsMatchTest {
    private val m = mapOf("emias" to "ЕМИАС", "beeline" to "Билайн", "mts" to "МТС", "mtc" to "МТС", "gosuslugi" to "Госуслуги")

    @Test fun exact() = assertEquals("Госуслуги", Orgs.find(m, "GOSUSLUGI"))
    @Test fun parts() = assertEquals("ЕМИАС", Orgs.find(m, "DIT_EMIAS"))
    @Test fun prefix() = assertEquals("Билайн", Orgs.find(m, "BeelineWiFi"))
    @Test fun latinMtc() = assertEquals("МТС", Orgs.find(m, "MTC"))
    @Test fun shortPrefixIgnored() = assertNull(Orgs.find(m, "MTSBank"))
    @Test fun unknown() = assertNull(Orgs.find(m, "Shop123"))
}
