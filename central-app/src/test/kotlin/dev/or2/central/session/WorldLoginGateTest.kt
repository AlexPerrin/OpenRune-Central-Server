package dev.or2.central.session

import dev.or2.central.auth.CompositePasswordHasher
import dev.or2.central.db.FlywayMigrator
import dev.or2.central.db.repositories.AccountRepository
import dev.or2.central.db.repositories.PunishmentService
import dev.or2.central.db.repositories.SessionRepository
import dev.or2.central.db.repositories.WorldOperationRepository
import dev.or2.central.db.repositories.WorldRepository
import dev.or2.central.social.CentralSocialRepository
import dev.or2.central.social.OnlinePresenceIndex
import dev.or2.central.social.SocialGraphPersistence
import dev.or2.central.social.SocialGraphStore
import dev.or2.central.social.SocialPresenceResolver
import dev.or2.central.social.SocialService
import dev.or2.central.worldlink.WorldConnection
import dev.or2.central.worldlink.WorldConnectionRegistry
import dev.or2.central.worldlink.protocol.WorldOpcodes
import io.netty.channel.embedded.EmbeddedChannel
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.time.Duration
import javax.sql.DataSource
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll

/** Logs in through [SessionService] against a migrated database, on a world with login restrictions. */
class WorldLoginGateTest {
    private val worlds = WorldRepository(dataSource)
    private val hasher = CompositePasswordHasher("bcrypt", 4)

    @BeforeTest
    fun reset() {
        execute("TRUNCATE accounts, realms, worlds RESTART IDENTITY CASCADE")
        execute("INSERT INTO realms (realm_id, name) VALUES (1, 'Main')")
        execute(
            "INSERT INTO worlds (world_id, host, activity, realm_id, login_restrictions_enabled) " +
                "VALUES ($WORLD_ID, 'localhost', 'Test', 1, 1)",
        )
        val hash = hasher.hash(PASSWORD)
        execute(
            "INSERT INTO accounts (account_name, password_hash, rights) VALUES " +
                "('Listed', '$hash', ''), ('Stranger', '$hash', ''), ('Staff', '$hash', 'ADMINISTRATOR')",
        )
    }

    @Test
    fun `whitelist only lets listed accounts in`() {
        gate("login_gate_whitelist_enabled = 1")
        whitelist("listed")

        assertAllowed("Listed")
        assertDenied("Stranger", WorldOpcodes.LOGIN_FAIL_WORLD_WHITELIST)
    }

    @Test
    fun `whitelist of another world does not count`() {
        execute("INSERT INTO worlds (world_id, host, activity, realm_id) VALUES (2, 'localhost', 'Other', 1)")
        gate("login_gate_whitelist_enabled = 1")
        whitelist("Listed")
        whitelist("Stranger", worldId = 2)

        assertDenied("Stranger", WorldOpcodes.LOGIN_FAIL_WORLD_WHITELIST)
    }

    @Test
    fun `empty whitelist restricts nobody`() {
        gate("login_gate_whitelist_enabled = 1")

        assertAllowed("Stranger")
    }

    @Test
    fun `rights gate works without a whitelist`() {
        gate("login_gate_rights_enabled = 1, login_min_rights_token = 'ADMINISTRATOR'")

        assertAllowed("Staff")
        assertDenied("Stranger", WorldOpcodes.LOGIN_FAIL_WORLD_RIGHTS)
    }

    @Test
    fun `total level gate works without a whitelist`() {
        gate("login_gate_min_level_enabled = 1, login_min_total_level = 100")

        assertDenied("Stranger", WorldOpcodes.LOGIN_FAIL_WORLD_MIN_LEVEL)
    }

    @Test
    fun `passing either the whitelist or the rights gate is enough`() {
        gate(
            "login_gate_whitelist_enabled = 1, login_gate_rights_enabled = 1, " +
                "login_min_rights_token = 'ADMINISTRATOR'",
        )
        whitelist("Listed")

        assertAllowed("Listed")
        assertAllowed("Staff")
        assertDenied("Stranger", WorldOpcodes.LOGIN_FAIL_WORLD_WHITELIST)
    }

    private fun assertAllowed(name: String) {
        val result = login(name)
        assertTrue(result.isSuccess, "$name should be let in, got $result")
    }

    private fun assertDenied(name: String, code: Int) {
        assertEquals(code, assertIs<LoginException>(login(name).exceptionOrNull()).code)
    }

    private fun gate(columns: String) = execute("UPDATE worlds SET $columns WHERE world_id = $WORLD_ID")

    private fun whitelist(name: String, worldId: Int = WORLD_ID) =
        execute("INSERT INTO world_login_whitelist (world_id, account_name) VALUES ($worldId, '$name')")

    private fun login(name: String): Result<LoginResult> {
        val sessions = SessionRepository(dataSource)
        val social = CentralSocialRepository(dataSource)
        val online = OnlinePresenceIndex()
        val service =
            SessionService(
                dataSource = dataSource,
                accountRepository = AccountRepository(dataSource),
                sessionRepository = sessions,
                punishmentService = PunishmentService(dataSource),
                worldRepository = worlds,
                worldOperationRepository = WorldOperationRepository(dataSource),
                passwordHasher = hasher,
                worldListCache = null,
                socialService =
                    SocialService(
                        SocialGraphStore(),
                        online,
                        SocialGraphPersistence(social),
                        social,
                        SocialPresenceResolver(sessions, social, online, 60_000L),
                        WorldConnectionRegistry(),
                    ),
            )
        val world = worlds.findForAuth(WORLD_ID)!!
        val connection =
            WorldConnection(worldId = WORLD_ID, channel = EmbeddedChannel(), handshakeDone = true).also {
                it.loginRestrictionsEnabled = world.loginRestrictionsEnabled
                it.loginMinTotalLevel = world.loginMinTotalLevel
                it.loginMinRightsToken = world.loginMinRightsToken
                it.loginGateMinLevelEnabled = world.loginGateMinLevelEnabled
                it.loginGateRightsEnabled = world.loginGateRightsEnabled
                it.loginGateWhitelistEnabled = world.loginGateWhitelistEnabled
            }
        return service.login(connection, name, PASSWORD, null)
    }

    private fun execute(sql: String) {
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute(sql) } }
    }

    companion object {
        private const val WORLD_ID = 1
        private const val PASSWORD = "Passw0rd!"

        private lateinit var postgres: EmbeddedPostgres
        private lateinit var dataSource: DataSource

        @BeforeAll
        @JvmStatic
        fun startDatabase() {
            postgres = EmbeddedPostgres.builder().setPGStartupWait(Duration.ofSeconds(60)).start()
            dataSource = postgres.postgresDatabase
            FlywayMigrator.migrate(dataSource)
        }

        @AfterAll
        @JvmStatic
        fun stopDatabase() {
            postgres.close()
        }
    }
}
