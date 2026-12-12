import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppSessionsTest {
    @Test
    fun `app logout refuses older tokens of that phone only`() {
        val phone = "100.99.0.1"
        val other = "100.99.0.2"
        AppSessions.record(phone, "manager", 1)
        val before = System.currentTimeMillis() - 5_000
        AppSessions.requestLogout(phone)
        assertNull(AppSessions.seen(phone))
        assertTrue(AppSessions.isLoggedOut(phone, before), "token issued before the logout")
        assertTrue(AppSessions.isLoggedOut(phone, null), "token without an issue time")
        assertFalse(AppSessions.isLoggedOut(phone, System.currentTimeMillis() + 1_000), "token from a new login")
        assertFalse(AppSessions.isLoggedOut(other, before), "another phone")
    }
}
