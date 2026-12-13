import asterisk.ModemUsbExpected
import asterisk.UsbDropout
import asterisk.UsbDropoutTracker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UsbDropoutTrackerTest {
    private val a = "1-1.4.3.3"
    private val b = "1-1.4.4.2"

    @Test
    fun `first snapshot and an unchanged bus report nothing`() {
        val t = UsbDropoutTracker()
        assertEquals(emptyList<UsbDropout>(), t.update(mapOf(a to 26, b to 10), 0))
        assertEquals(emptyList<UsbDropout>(), t.update(mapOf(a to 26, b to 10), 3_000))
    }

    @Test
    fun `a modem that leaves and comes back is reported once with the gap`() {
        val t = UsbDropoutTracker()
        t.update(mapOf(a to 26, b to 10), 0)
        assertEquals(emptyList<UsbDropout>(), t.update(mapOf(b to 10), 3_000))
        assertEquals(emptyList<UsbDropout>(), t.update(mapOf(b to 10), 6_000))
        assertEquals(listOf(UsbDropout(a, 3_000, back = true, downMs = 12_000)), t.update(mapOf(a to 32, b to 10), 15_000))
        assertEquals(emptyList<UsbDropout>(), t.update(mapOf(a to 32, b to 10), 18_000))
    }

    @Test
    fun `a new device number between two polls is a dropout`() {
        val t = UsbDropoutTracker()
        t.update(mapOf(a to 26), 0)
        assertEquals(listOf(UsbDropout(a, 3_000, back = true, downMs = null)), t.update(mapOf(a to 27), 3_000))
    }

    @Test
    fun `a modem that stays away is reported once, and not again when it returns`() {
        val t = UsbDropoutTracker(goneAlertMs = 10_000)
        t.update(mapOf(a to 26), 0)
        t.update(emptyMap(), 3_000)
        assertEquals(emptyList<UsbDropout>(), t.update(emptyMap(), 12_000))
        assertEquals(listOf(UsbDropout(a, 3_000, back = false, downMs = 10_000)), t.update(emptyMap(), 13_000))
        assertEquals(emptyList<UsbDropout>(), t.update(emptyMap(), 16_000))
        assertEquals(emptyList<UsbDropout>(), t.update(mapOf(a to 30), 19_000))
    }

    @Test
    fun `an expected re-enumeration is marked per port and for all ports`() {
        val now = System.currentTimeMillis()
        ModemUsbExpected.expect("1-9.9.9", 60_000)
        assertTrue(ModemUsbExpected.isExpected("1-9.9.9", now + 1_000))
        assertFalse(ModemUsbExpected.isExpected("1-9.9.8", now + 1_000))
        assertFalse(ModemUsbExpected.isExpected("1-9.9.9", now + 120_000))
    }
}
