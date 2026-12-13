import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.DriverManager

/**
 * After a DataBase read returns, the backend's connection holds no lock on the database file,
 * so a second connection can write at once. Checked for the reads that return from inside
 * their result loop.
 */
class DbLockReleaseTest {

    private fun freshDbFile(): String {
        val f = Files.createTempFile("shopmgr-lock-test", ".db")
        Files.deleteIfExists(f)
        return f.toString()
    }

    /** Commits a write from a second connection; throws SQLITE_BUSY if another connection holds a lock. */
    private fun writeFromSecondConnection(path: String) {
        DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout=0")
                st.executeUpdate("UPDATE managers SET name = name || ''")
            }
        }
    }

    @Test
    fun `successful manager login leaves no lock`() {
        val path = freshDbFile()
        val db = DataBase(path)
        db.addManagerForOwner(1, "Mgr", "mgr", "pw", null)
        writeFromSecondConnection(path)

        assertNotNull(db.authenticateManager("mgr", "pw"))
        writeFromSecondConnection(path)
    }

    @Test
    fun `manager lookups leave no lock`() {
        val path = freshDbFile()
        val db = DataBase(path)
        val id = db.addManagerForOwner(1, "Mgr", "mgr", "pw", null)

        assertNotNull(db.getManagerById(id))
        writeFromSecondConnection(path)
        assertNotNull(db.getManagerByUsername("mgr"))
        writeFromSecondConnection(path)
    }
}
