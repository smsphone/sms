package app.phoneapps.sms.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SimLabelTest {
    @Test fun slotAndName() {
        assertEquals("SIM 1 · МТС", SimLabel.of(0, false, "МТС"))
        assertEquals("eSIM 2 · Tele2", SimLabel.of(1, true, " Tele2 "))
        assertEquals("SIM 3 · МТС", SimLabel.of(2, false, "МТС"))
    }

    @Test fun systemNameIsNotRepeated() {
        assertEquals("SIM 1", SimLabel.of(0, false, "SIM 1"))
        assertEquals("SIM 2", SimLabel.of(1, false, "CARD 2"))
        assertEquals("eSIM 2", SimLabel.of(1, true, ""))
        assertEquals("SIM", SimLabel.of(-1, false, ""))
    }

    @Test fun ownNameStays() = assertEquals("SIM 1 · SIM рабочая", SimLabel.of(0, false, "SIM рабочая"))

    @Test fun pickOrder() {
        val active = listOf(3, 7, 9)
        assertEquals(7, SimPick.of(7, 3, 9, active)) // выбранная вручную важнее
        assertEquals(3, SimPick.of(-1, 3, 9, active)) // потом последняя переписка
        assertEquals(9, SimPick.of(-1, -1, 9, active)) // потом SIM по умолчанию
        assertEquals(3, SimPick.of(-1, -1, -1, active)) // «спрашивать каждый раз» — первая
    }

    @Test fun removedSimIsSkipped() {
        assertEquals(9, SimPick.of(5, 4, 9, listOf(3, 9)))
        assertEquals(-1, SimPick.of(5, 4, 9, emptyList()))
    }
}
