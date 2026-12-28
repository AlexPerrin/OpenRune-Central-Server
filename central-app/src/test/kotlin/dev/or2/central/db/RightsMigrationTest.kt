package dev.or2.central.db

import dev.or2.central.account.Rights
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import org.flywaydb.core.Flyway

class RightsMigrationTest {
    @Test
    fun `accounts keep canonical rights and older modlevel tokens become the rights they name`() {
        val expected =
            mapOf(
                "" to Rights.NONE,
                "MOD" to Rights.MOD,
                "ADMIN" to Rights.ADMINISTRATOR,
                "ADMINISTRATOR" to Rights.ADMINISTRATOR,
                "MOD,ADMINISTRATOR" to Rights.ADMINISTRATOR,
                "modlevel.player" to Rights.NONE,
                "modlevel.moderator" to Rights.MOD,
                "modlevel.admin" to Rights.ADMINISTRATOR,
                "modlevel.owner" to Rights.ADMINISTRATOR,
            )
        EmbeddedPostgres.builder().setPGStartupWait(Duration.ofSeconds(60)).start().use { postgres ->
            val dataSource = postgres.postgresDatabase
            Flyway
                .configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .schemas("public")
                .target("28")
                .load()
                .migrate()
            dataSource.connection.use { conn ->
                conn.prepareStatement("INSERT INTO accounts (account_name, password_hash, rights) VALUES (?, '', ?)").use { ps ->
                    expected.keys.forEachIndexed { index, column ->
                        ps.setString(1, "account$index")
                        ps.setString(2, column)
                        ps.executeUpdate()
                    }
                }
            }

            FlywayMigrator.migrate(dataSource)

            val migrated =
                dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeQuery("SELECT rights FROM accounts ORDER BY id").use { rs ->
                            buildList { while (rs.next()) add(rs.getString("rights")) }
                        }
                    }
                }
            assertEquals(expected.values.toList(), migrated.map(Rights::fromRightsColumn))
            expected.keys.zip(migrated).filterNot { (before, _) -> before.startsWith("modlevel.") }.forEach { (before, after) ->
                assertEquals(before, after)
            }
        }
    }
}
