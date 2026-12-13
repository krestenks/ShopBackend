import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * DataBase calls made while a second connection (sqlite3 on the edge) holds a lock on the file
 * for 1 s wait for the lock and then succeed: reads, autocommit writes and transactions.
 */
class DbExternalLockTest {

    private class Setup(val db: DataBase, val path: String, val managerId: Int, val therapist: Int)

    private fun setup(): Setup {
        val f = Files.createTempFile("ext-lock-test", ".db")
        Files.deleteIfExists(f)
        val db = DataBase(f.toString())
        val shop = db.addShopForOwner(1, "ShopA", null, null)
        db.addEmployee("Mai", null)
        val mai = db.getAllEmployees().maxOf { it.id }
        db.assignEmployeeToShop(mai, shop, exclusive = true)
        val mgr = db.addManagerForOwner(1, "Mgr", "mgr", "pw", null)
        return Setup(db, f.toString(), mgr, mai)
    }

    /** Opens a second connection, runs [begin], holds the lock for [holdMs], then commits. Returns once the lock is held. */
    private fun holdLock(path: String, begin: String, holdMs: Long): Thread {
        val locked = CountDownLatch(1)
        val t = thread {
            DriverManager.getConnection("jdbc:sqlite:$path").use { c: Connection ->
                c.createStatement().use { st ->
                    st.execute("PRAGMA busy_timeout=0")
                    st.execute(begin)
                    st.executeUpdate("UPDATE managers SET name = name || ''")
                }
                locked.countDown()
                Thread.sleep(holdMs)
                c.createStatement().use { it.execute("COMMIT") }
            }
        }
        locked.await()
        return t
    }

    private fun job(line: Int, cash: Long) = AccountJobDto(line = line, cash = cash, mobilepay = 0, revolut = 0, food = 0, mobilepay2 = null)

    private val calls: List<Pair<String, (Setup) -> Unit>> = listOf(
        "read getManagerById" to { s -> s.db.getManagerById(s.managerId) },
        "autocommit write updateManager" to { s -> s.db.updateManager(s.managerId, "Mgr2", "", "mgr") },
        "transaction applyCallPoolChanges" to { s -> s.db.applyCallPoolChanges(listOf(CallPoolChange(s.managerId, null, false))) },
        "transaction saveAccountsDay" to { s -> s.db.saveAccountsDay(s.therapist, LocalDate.of(2026, 11, 10), listOf(job(1, 100))) },
    )

    /** BEGIN IMMEDIATE holds a RESERVED lock (written, not committed); BEGIN EXCLUSIVE holds the lock used while committing. */
    private fun assertAllSucceedDuring(begin: String) {
        for ((label, call) in calls) {
            val s = setup()
            val t = holdLock(s.path, begin, 1000)
            val result = runCatching { call(s) }
            t.join()
            assertTrue(result.isSuccess, "$label during '$begin' held 1 s: ${result.exceptionOrNull()?.message}")
        }
    }

    @Test
    fun `calls wait for a 1 s uncommitted write by another connection`() = assertAllSucceedDuring("BEGIN IMMEDIATE")

    @Test
    fun `calls wait for a 1 s commit lock by another connection`() = assertAllSucceedDuring("BEGIN EXCLUSIVE")
}
