import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * The duty and call-pool matrix: what it shows, and which changes it applies or refuses.
 * Runs against a throwaway on-disk SQLite DB (no Asterisk).
 */
class CallPoolMatrixTest {

    private class Fixture {
        val db: DataBase = run {
            val f = Files.createTempFile("shopmgr-test", ".db")
            Files.deleteIfExists(f)
            DataBase(f.toString())
        }
        val matrix = CallPoolMatrix(db)
        val owner = 1
        val otherOwner = db.addOwner("Other", "other")
        val shopA = db.addShopForOwner(owner, "Shop A", null, null)
        val shopB = db.addShopForOwner(owner, "Shop B", null, null)
        val otherShop = db.addShopForOwner(otherOwner, "Other shop", null, null)
        val jiji = db.addManagerForOwner(owner, "Jiji", "jiji", "pw", null)
        val sky = db.addManagerForOwner(owner, "Sky", "sky", "pw", null)
        val stranger = db.addManagerForOwner(otherOwner, "Stranger", "stranger", "pw", null)
    }

    @Test
    fun `the matrix shows only the owner's managers and shops`() {
        val f = Fixture()
        val view = f.matrix.load(f.owner)
        assertEquals(listOf(f.shopA, f.shopB), view.shops.map { it.id })
        assertEquals(listOf(f.jiji, f.sky), view.managers.map { it.id })
    }

    @Test
    fun `the matrix shows pool membership, primary shops, duty and phone lines`() {
        val f = Fixture()
        f.db.addManagerToShopPool(f.shopA, f.sky)
        f.db.updateShop(f.shopB, "Shop B", null, null, f.jiji)
        f.db.setManagerDuty(f.sky, false)
        f.db.upsertShopTelephonyConfig(ShopTelephonyConfig(shopId = f.shopA, imsi = "238000000000001"))

        val view = f.matrix.load(f.owner)
        val sky = view.managers.single { it.id == f.sky }
        val jiji = view.managers.single { it.id == f.jiji }
        assertEquals(listOf(f.shopA), sky.poolShopIds)
        assertFalse(sky.onDuty)
        assertEquals(listOf(f.shopB), jiji.primaryShopIds)
        assertTrue(jiji.onDuty, "no duty row means on duty")
        assertTrue(view.shops.single { it.id == f.shopA }.hasLine)
        assertFalse(view.shops.single { it.id == f.shopB }.hasLine)
    }

    @Test
    fun `duty and pool changes are applied together`() {
        val f = Fixture()
        val applied = f.matrix.apply(
            f.owner,
            listOf(
                CallPoolChange(f.sky, null, false),
                CallPoolChange(f.sky, f.shopA, true),
                CallPoolChange(f.jiji, f.shopB, true),
            ),
        )
        assertEquals(3, applied.lines.size)
        assertTrue(applied.poolChanged)
        assertFalse(f.db.isManagerOnDuty(f.sky))
        assertEquals(listOf(f.sky), f.db.getShopPoolManagerIds(f.shopA))
        assertEquals(listOf(f.jiji), f.db.getShopPoolManagerIds(f.shopB))
    }

    @Test
    fun `a change equal to the current value is not applied`() {
        val f = Fixture()
        f.db.addManagerToShopPool(f.shopA, f.sky)
        val applied = f.matrix.apply(
            f.owner,
            listOf(CallPoolChange(f.sky, f.shopA, true), CallPoolChange(f.sky, null, true)),
        )
        assertEquals(emptyList<String>(), applied.lines)
        assertFalse(applied.poolChanged)
    }

    @Test
    fun `a duty-only change does not ask for a dialplan update`() {
        val f = Fixture()
        val applied = f.matrix.apply(f.owner, listOf(CallPoolChange(f.sky, null, false)))
        assertEquals(1, applied.lines.size)
        assertFalse(applied.poolChanged)
    }

    @Test
    fun `a pool change on the manager's primary shop is refused`() {
        val f = Fixture()
        f.db.updateShop(f.shopB, "Shop B", null, null, f.jiji)
        assertThrows(CallPoolMatrix.RefusedException::class.java) {
            f.matrix.apply(f.owner, listOf(CallPoolChange(f.jiji, f.shopB, false)))
        }
    }

    @Test
    fun `a manager of another owner is refused`() {
        val f = Fixture()
        assertThrows(CallPoolMatrix.RefusedException::class.java) {
            f.matrix.apply(f.owner, listOf(CallPoolChange(f.stranger, null, false)))
        }
        assertTrue(f.db.isManagerOnDuty(f.stranger))
    }

    @Test
    fun `a shop of another owner is refused`() {
        val f = Fixture()
        assertThrows(CallPoolMatrix.RefusedException::class.java) {
            f.matrix.apply(f.owner, listOf(CallPoolChange(f.sky, f.otherShop, true)))
        }
        assertEquals(emptyList<Int>(), f.db.getShopPoolManagerIds(f.otherShop))
    }

    @Test
    fun `without an owner filter, a manager cannot join another owner's shop`() {
        val f = Fixture()
        assertThrows(CallPoolMatrix.RefusedException::class.java) {
            f.matrix.apply(null, listOf(CallPoolChange(f.sky, f.otherShop, true)))
        }
        assertEquals(emptyList<Int>(), f.db.getShopPoolManagerIds(f.otherShop))
    }

    @Test
    fun `without an owner filter, a manager can join their own owner's shop`() {
        val f = Fixture()
        f.matrix.apply(null, listOf(CallPoolChange(f.sky, f.shopA, true)))
        assertEquals(listOf(f.sky), f.db.getShopPoolManagerIds(f.shopA))
    }

    @Test
    fun `an existing cross-owner membership can be removed`() {
        val f = Fixture()
        f.db.addManagerToShopPool(f.otherShop, f.sky)
        f.matrix.apply(null, listOf(CallPoolChange(f.sky, f.otherShop, false)))
        assertEquals(emptyList<Int>(), f.db.getShopPoolManagerIds(f.otherShop))
    }

    @Test
    fun `the matrix marks a manager-shop pair of different owners`() {
        val f = Fixture()
        val view = f.matrix.load(null)
        val sky = view.managers.single { it.id == f.sky }
        assertTrue(sky.canJoin(view.shops.single { it.id == f.shopA }))
        assertFalse(sky.canJoin(view.shops.single { it.id == f.otherShop }))
    }

    @Test
    fun `one refused change means none of the list is applied`() {
        val f = Fixture()
        assertThrows(CallPoolMatrix.RefusedException::class.java) {
            f.matrix.apply(
                f.owner,
                listOf(CallPoolChange(f.sky, null, false), CallPoolChange(f.stranger, null, false)),
            )
        }
        assertTrue(f.db.isManagerOnDuty(f.sky), "the valid change in the same list must not be applied")
    }

    @Test
    fun `the last change for a cell counts`() {
        val f = Fixture()
        f.matrix.apply(
            f.owner,
            listOf(CallPoolChange(f.sky, f.shopA, true), CallPoolChange(f.sky, f.shopA, false)),
        )
        assertEquals(emptyList<Int>(), f.db.getShopPoolManagerIds(f.shopA))
    }

    @Test
    fun `can_manage_pools is off by default and can be set`() {
        val f = Fixture()
        assertFalse(f.db.getManagerCanManagePools(f.jiji))
        f.db.setManagerCanManagePools(f.jiji, true)
        assertTrue(f.db.getManagerCanManagePools(f.jiji))
        assertFalse(f.db.getManagerCanManagePools(f.sky))
    }
}
