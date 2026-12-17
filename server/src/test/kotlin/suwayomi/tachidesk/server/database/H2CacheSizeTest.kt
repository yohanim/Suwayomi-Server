package suwayomi.tachidesk.server.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager

class H2CacheSizeTest {
    @TempDir
    lateinit var dir: Path

    private fun cacheMb(url: String): Int =
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { statement ->
                statement
                    .executeQuery("SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = 'info.CACHE_MAX_SIZE'")
                    .use { rows ->
                        rows.next()
                        rows.getString(1).toInt()
                    }
            }
        }

    @Test
    fun `a positive size is added to the URL in KB`() {
        assertEquals("jdbc:h2:/data/database;CACHE_SIZE=65536", DBManager.h2JdbcUrl("/data", 64))
    }

    @Test
    fun `zero leaves the URL as it was`() {
        assertEquals("jdbc:h2:/data/database", DBManager.h2JdbcUrl("/data", 0))
    }

    @Test
    fun `the database opens with the configured cache and keeps it when the setting is 0`() {
        val root = dir.toString().replace('\\', '/')

        assertEquals(16, cacheMb(DBManager.h2JdbcUrl(root, 0)), "H2's own default")
        assertEquals(64, cacheMb(DBManager.h2JdbcUrl(root, 64)))
        assertEquals(64, cacheMb(DBManager.h2JdbcUrl(root, 0)), "stored in the database")
        assertEquals(32, cacheMb(DBManager.h2JdbcUrl(root, 32)))
    }
}
