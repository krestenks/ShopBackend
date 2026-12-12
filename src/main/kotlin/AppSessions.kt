import java.util.concurrent.ConcurrentHashMap

/**
 * The account each phone's app last made an authenticated request with, by the phone's address.
 * Kept in memory; filled again by the apps' next requests after a backend restart.
 */
object AppSessions {
    data class Seen(val role: String, val userId: Int, val atMillis: Long)

    private val byAddress = ConcurrentHashMap<String, Seen>()

    /** Time of a logout requested for the phone at an address; tokens issued before it are refused. */
    private val logoutAt = ConcurrentHashMap<String, Long>()

    fun record(address: String, role: String, userId: Int) {
        byAddress[address] = Seen(role, userId, System.currentTimeMillis())
    }

    fun forget(address: String) {
        byAddress.remove(address)
    }

    fun seen(address: String): Seen? = byAddress[address]

    /** Logs out the app on the phone at [address]: its tokens issued before now are refused. */
    fun requestLogout(address: String) {
        logoutAt[address] = System.currentTimeMillis()
        byAddress.remove(address)
    }

    /**
     * True when a logout was requested for [address] after the token was issued. A token without
     * an issue time counts as issued before the logout.
     */
    fun isLoggedOut(address: String, issuedAtMillis: Long?): Boolean {
        val at = logoutAt[address] ?: return false
        return issuedAtMillis == null || issuedAtMillis + 1000 <= at
    }
}
