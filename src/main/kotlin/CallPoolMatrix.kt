import kotlinx.serialization.Serializable

/** One duty or pool cell to set. [shopId] null means the manager's duty; otherwise pool membership of that shop. */
@Serializable
data class CallPoolChange(val managerId: Int, val shopId: Int? = null, val value: Boolean)

@Serializable
data class CallPoolShop(val id: Int, val name: String, val hasLine: Boolean, val ownerId: Int? = null)

@Serializable
data class CallPoolManager(
    val id: Int,
    val name: String,
    val onDuty: Boolean,
    /** Shops whose call pool contains this manager. */
    val poolShopIds: List<Int>,
    /** Shops where this manager is the primary manager (set on the shop edit page). */
    val primaryShopIds: List<Int>,
    val ownerId: Int? = null,
) {
    /** A pool cell can be set only when the manager and the shop have the same, known owner. */
    fun canJoin(shop: CallPoolShop): Boolean = ownerId != null && ownerId == shop.ownerId
}

@Serializable
data class CallPoolMatrixView(val shops: List<CallPoolShop>, val managers: List<CallPoolManager>)

@Serializable
data class CallPoolChangeRequest(val changes: List<CallPoolChange>)

@Serializable
data class CallPoolChangeResult(val applied: List<String>, val matrix: CallPoolMatrixView)

/**
 * Duty and call-pool membership of every manager for every shop of one owner, and the
 * validated way to change it. Used by the web page `/managers/matrix` and the app.
 */
class CallPoolMatrix(private val db: DataBase) {

    /** Thrown when a change is refused; the message is shown to the user. */
    class RefusedException(message: String) : Exception(message)

    /**
     * The matrix for [ownerId], or for all owners when [ownerId] is null. [shopLimit] limits it to
     * those shops and to the managers who are primary or in the pool of one of them; null means no limit.
     */
    fun load(ownerId: Int?, shopLimit: Set<Int>? = null): CallPoolMatrixView {
        val shops = (if (ownerId != null) db.getShopsByOwner(ownerId) else db.getAllShops())
            .filter { shopLimit == null || it.id in shopLimit }
            .sortedBy { it.id }
        val shopManagerIds = shopLimit?.let { shops.flatMap { s -> db.getManagerIdsForShop(s.id) }.toSet() }
        val managers = (if (ownerId != null) db.getManagersByOwner(ownerId) else db.getAllManagers())
            .filter { shopManagerIds == null || it.id in shopManagerIds }
            .sortedBy { it.name.lowercase() }
        val lineShopIds = runCatching { db.getAllConfiguredShopTelephonyConfigs().map { it.shopId }.toSet() }
            .getOrDefault(emptySet())
        val poolByShop = shops.associate { it.id to db.getShopPoolManagerIds(it.id).toSet() }
        return CallPoolMatrixView(
            shops = shops.map { CallPoolShop(it.id, it.name, it.id in lineShopIds, db.getOwnerIdForShop(it.id)) },
            managers = managers.map { m ->
                CallPoolManager(
                    id = m.id,
                    name = m.name,
                    onDuty = db.isManagerOnDuty(m.id),
                    poolShopIds = shops.filter { m.id in poolByShop[it.id].orEmpty() }.map { it.id },
                    primaryShopIds = shops.filter { it.managerId == m.id }.map { it.id },
                    ownerId = db.getOwnerIdForManager(m.id),
                )
            },
        )
    }

    /**
     * Applies the changes that differ from the current state, all or none, and returns a
     * line per applied change. Refuses a manager or shop outside [ownerId] (null = any owner)
     * and a pool change on a shop where the manager is the primary manager.
     */
    fun apply(ownerId: Int?, changes: List<CallPoolChange>, shopLimit: Set<Int>? = null): Applied {
        val current = load(ownerId, shopLimit)
        val managers = current.managers.associateBy { it.id }
        val shops = current.shops.associateBy { it.id }

        val effective = mutableListOf<CallPoolChange>()
        val lines = mutableListOf<String>()
        // One change per cell; the last one for a cell counts.
        for (c in changes.associateBy { it.managerId to it.shopId }.values) {
            val m = managers[c.managerId] ?: throw RefusedException("Manager ${c.managerId} is not one of this owner's managers.")
            if (c.shopId == null) {
                if (m.onDuty == c.value) continue
                effective += c
                lines += "${m.name} ${if (c.value) "on duty" else "off duty"}"
            } else {
                val shop = shops[c.shopId] ?: throw RefusedException("Shop ${c.shopId} is not one of this owner's shops.")
                if (c.shopId in m.primaryShopIds) {
                    throw RefusedException("${m.name} is the primary manager of ${shop.name}; change that on the shop page.")
                }
                // Removing is allowed, so a cross-owner membership that already exists can be cleared.
                if (c.value && !m.canJoin(shop)) {
                    throw RefusedException("${m.name} and ${shop.name} belong to different owners.")
                }
                if ((c.shopId in m.poolShopIds) == c.value) continue
                effective += c
                lines += "${m.name} ${if (c.value) "added to" else "removed from"} ${shop.name}"
            }
        }
        db.applyCallPoolChanges(effective)
        return Applied(lines, poolChanged = effective.any { it.shopId != null })
    }

    /** The applied changes as text lines; [poolChanged] is true when the dialplan must be regenerated. */
    data class Applied(val lines: List<String>, val poolChanged: Boolean)
}
