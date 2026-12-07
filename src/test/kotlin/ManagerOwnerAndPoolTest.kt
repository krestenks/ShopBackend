import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * Owner scoping and call-pool membership.
 *
 * Every owner-scoped query filters on `owner_id = ?`, which never matches NULL, so a manager
 * written without an owner is invisible to the owner pages and is dropped from a shop's pool the
 * next time that shop is saved there. `addManagerForOwner` is the only way to create a manager,
 * so the owner is always set.
 *
 * Pool membership has two primitives. [DataBase.setShopPool] replaces a shop's whole pool, which
 * is what the shop form posts. [DataBase.addManagerToShopPool] and
 * [DataBase.removeManagerFromShopPool] change one membership and leave the rest alone.
 * Runs against a throwaway on-disk SQLite DB (no Asterisk).
 */
class ManagerOwnerAndPoolTest {

    /** Path of the database [freshDb] created last, so a test can reach it on its own connection. */
    private lateinit var dbPath: String

    private fun freshDb(): DataBase {
        val f = Files.createTempFile("shopmgr-test", ".db")
        Files.deleteIfExists(f) // let DataBase create it fresh
        dbPath = f.toString()
        return DataBase(dbPath)
    }

    /** Writes the pre-fix state - an ownerless manager - which no production code can produce. */
    private fun clearOwner(managerId: Int) {
        java.sql.DriverManager.getConnection("jdbc:sqlite:$dbPath").use { c ->
            c.createStatement().use { it.execute("UPDATE managers SET owner_id = NULL WHERE id = $managerId") }
        }
    }

    // ── Owner scoping ────────────────────────────────────────────────────────

    @Test
    fun `a created manager belongs to its owner`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        assertTrue(db.isManagerOwnedBy(id, 1), "the manager must belong to owner 1")
    }

    @Test
    fun `a manager of one owner does not belong to another`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        assertFalse(db.isManagerOwnedBy(id, 2), "owner 2 must not own owner 1's manager")
    }

    @Test
    fun `setManagerOwner repairs a manager written without an owner`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Cat", "cat", "pw", null)
        clearOwner(id)
        assertFalse(db.isManagerOwnedBy(id, 1), "the fixture must start ownerless")

        db.setManagerOwner(id, 1)
        assertTrue(db.isManagerOwnedBy(id, 1), "the repair must set the owner")
    }

    // ── Pool membership is additive ──────────────────────────────────────────

    @Test
    fun `adding one manager to a pool keeps the managers already in it`() {
        val db = freshDb()
        val first = db.addManagerForOwner(1, "Jiji", "jiji", "pw", null)
        val second = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        db.setShopPool(7, listOf(first))

        db.addManagerToShopPool(7, second)

        assertEquals(listOf(first, second), db.getShopPoolManagerIds(7).sorted())
    }

    @Test
    fun `adding a manager who is already in the pool changes nothing`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        db.addManagerToShopPool(7, id)
        db.addManagerToShopPool(7, id)
        assertEquals(listOf(id), db.getShopPoolManagerIds(7))
    }

    @Test
    fun `removing a manager leaves the rest of the pool in place`() {
        val db = freshDb()
        val keep = db.addManagerForOwner(1, "Jiji", "jiji", "pw", null)
        val drop = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        db.setShopPool(7, listOf(keep, drop))

        db.removeManagerFromShopPool(7, drop)

        assertEquals(listOf(keep), db.getShopPoolManagerIds(7))
    }

    @Test
    fun `removing a manager who is not in the pool changes nothing`() {
        val db = freshDb()
        val keep = db.addManagerForOwner(1, "Jiji", "jiji", "pw", null)
        val absent = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        db.setShopPool(7, listOf(keep))

        db.removeManagerFromShopPool(7, absent)

        assertEquals(listOf(keep), db.getShopPoolManagerIds(7))
    }

    @Test
    fun `a pool change applies to one shop only`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        db.addManagerToShopPool(7, id)
        db.addManagerToShopPool(8, id)

        db.removeManagerFromShopPool(7, id)

        assertEquals(emptyList<Int>(), db.getShopPoolManagerIds(7))
        assertEquals(listOf(id), db.getShopPoolManagerIds(8), "shop 8 must be untouched")
    }

    // ── Duty ─────────────────────────────────────────────────────────────────

    @Test
    fun `a manager with no duty row counts as on duty`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        assertTrue(db.isManagerOnDuty(id), "absent duty row means on duty")
    }

    @Test
    fun `setting a manager off duty takes them out of the shop's ring list`() {
        val db = freshDb()
        val onCall = db.addManagerForOwner(1, "Jiji", "jiji", "pw", null)
        val resting = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        db.setShopPool(7, listOf(onCall, resting))

        db.setManagerDuty(resting, false)

        assertFalse(db.isManagerOnDuty(resting))
        assertEquals(listOf(onCall), db.getOnDutyManagerIdsForShop(7).sorted())
        assertTrue(
            db.getShopPoolManagerIds(7).contains(resting),
            "off duty removes them from the ring list, not from the pool",
        )
    }

    @Test
    fun `duty can be set back on`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Cat", "cat", "pw", null)
        db.setManagerDuty(id, false)
        db.setManagerDuty(id, true)
        assertTrue(db.isManagerOnDuty(id))
    }

    @Test
    fun `a pooled manager covers the shop`() {
        val db = freshDb()
        val id = db.addManagerForOwner(1, "Sky", "sky", "pw", null)
        db.addManagerToShopPool(7, id)
        assertTrue(db.getManagerIdsForShop(7).contains(id), "the pool feeds the covering set")
    }
}
