import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * A phone number that is a customer of two owners has one customer row per owner.
 * Conversation lists show each conversation once, whichever owners know the number.
 */
class SmsConversationOwnerJoinTest {

    private val phone = "+4551000200"

    private fun dbWithSharedCustomer(): Pair<DataBase, Int> {
        val f = Files.createTempFile("conv-owner-join", ".db").also { Files.deleteIfExists(it) }
        val db = DataBase(f.toString())
        val shopOwner1 = db.addShopForOwner(1, "Alpha", null, null)
        val shopOwner2 = db.addShopForOwner(2, "Beta", null, null)
        db.insertNewCustomer(phone, shopOwner2)
        db.insertNewCustomer(phone, shopOwner1)
        db.insertSmsMessage(shopOwner1, null, phone, phone, "+4500000000", "Your address?", "inbound", "received")
        return db to shopOwner1
    }

    @Test
    fun `all-conversations lists a shared customer once`() {
        val (db, shop) = dbWithSharedCustomer()
        assertEquals(1, db.getAllSmsConversationsAcrossShops(listOf(shop)).size)
    }

    @Test
    fun `per-shop conversations list a shared customer once`() {
        val (db, shop) = dbWithSharedCustomer()
        assertEquals(1, db.getSmsConversations(shop).size)
    }

    @Test
    fun `thread search lists a shared customer once`() {
        val (db, shop) = dbWithSharedCustomer()
        assertEquals(1, db.searchSmsThreads(listOf(shop), "51000200").size)
    }
}
