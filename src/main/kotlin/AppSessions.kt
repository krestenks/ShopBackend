import java.util.concurrent.ConcurrentHashMap

/**
 * The account each phone's app last made an authenticated request with, by the phone's address.
 * Kept in memory; filled again by the apps' next requests after a backend restart.
 */
object AppSessions {
    data class Seen(val role: String, val userId: Int, val atMillis: Long)

    private val byAddress = ConcurrentHashMap<String, Seen>()

    fun record(address: String, role: String, userId: Int) {
        byAddress[address] = Seen(role, userId, System.currentTimeMillis())
    }

    fun forget(address: String) {
        byAddress.remove(address)
    }

    fun seen(address: String): Seen? = byAddress[address]
}
