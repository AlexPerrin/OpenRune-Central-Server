package dev.or2.central.config

import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CentralConfigLoadTest {
    private fun writeConfig(yaml: String): Path {
        val file = createTempDirectory("central-config-test").resolve("central-config.yaml")
        file.writeText(yaml)
        return file
    }

    @Test
    fun `reads values from the yaml file`() {
        val file =
            writeConfig(
                """
                openrune:
                  serverName: openrune
                  http:
                    port: 9090
                  database:
                    host: '127.0.0.1'
                    port: 5432
                    name: 'openrune_central'
                    user: 'openrune'
                    password: 'secret'
                    poolSize: 7
                  session:
                    ttlMs: 60000
                  worldLink:
                    port: 9091
                  javConfig:
                    revision: 239
                    configProps:
                      title: 'openrune'
                      param: '17=https://central.openrune-rsps.com/worldslist.ws'
                """.trimIndent(),
            )

        val config = CentralConfig.load(file, required = true)

        assertEquals("openrune", config.serverName)
        assertEquals(9090, config.http.port)
        assertEquals("127.0.0.1", config.database.host)
        assertEquals("openrune_central", config.database.name)
        assertEquals("openrune", config.database.user)
        assertEquals("secret", config.database.password)
        assertEquals(7, config.database.poolSize)
        assertEquals(60_000L, config.session.ttlMs)
        assertEquals(9091, config.worldLink.port)
        assertEquals(239, config.javConfig.revision)
        assertEquals(
            "17=https://central.openrune-rsps.com/worldslist.ws",
            config.javConfig.configProps["param"],
        )
    }

    @Test
    fun `reads indexed jav config props keyed as param=N`() {
        val file =
            writeConfig(
                """
                openrune:
                  javConfig:
                    configProps:
                      param=17: 'https://central.openrune-rsps.com/worldslist.ws'
                      param=25: '238'
                      msg=ok: 'OK'
                """.trimIndent(),
            )

        val config = CentralConfig.load(file, required = true)

        assertEquals(
            "https://central.openrune-rsps.com/worldslist.ws",
            config.javConfig.configProps["param=17"],
        )
        assertEquals("238", config.javConfig.configProps["param=25"])
        assertEquals("OK", config.javConfig.configProps["msg=ok"])
    }

    @Test
    fun `resolves the jdbc url from the file instead of falling back to defaults`() {
        val file =
            writeConfig(
                """
                openrune:
                  database:
                    host: db.example.com
                    port: 5432
                    name: openrune_central
                    user: openrune
                    password: pw
                """.trimIndent(),
            )

        val config = CentralConfig.load(file, required = true)

        assertTrue(config.database.host.isNotBlank(), "database.host must come from the file")
        assertEquals(
            "jdbc:postgresql://db.example.com:5432/openrune_central",
            config.resolvedJdbcUrl(),
        )
    }

    @Test
    fun `jdbc url wins over host and name`() {
        val file =
            writeConfig(
                """
                openrune:
                  jdbc:
                    url: 'jdbc:postgresql://127.0.0.1:5432/openrune_central'
                  database:
                    host: ignored.example.com
                    name: ignored
                    user: openrune
                    password: pw
                """.trimIndent(),
            )

        val config = CentralConfig.load(file, required = true)

        assertEquals("jdbc:postgresql://127.0.0.1:5432/openrune_central", config.resolvedJdbcUrl())
        assertEquals("openrune", config.resolvedDbUser())
        assertEquals("pw", config.resolvedDbPassword())
    }

    @Test
    fun `missing required file is an error`() {
        val missing = createTempDirectory("central-config-test").resolve("absent.yaml")

        assertFailsWith<IllegalStateException> { CentralConfig.load(missing, required = true) }
    }

    @Test
    fun `missing optional file falls back to defaults`() {
        val missing = createTempDirectory("central-config-test").resolve("absent.yaml")

        val config = CentralConfig.load(missing, required = false, env = emptyMap())

        assertEquals("", config.database.host)
        assertEquals(8080, config.http.port)
    }

    @Test
    fun `environment variables apply without a file`() {
        val missing = createTempDirectory("central-config-test").resolve("absent.yaml")
        val env =
            mapOf(
                "OPENRUNE_SERVER_NAME" to "from-env",
                "OPENRUNE_DB_HOST" to "env-host",
                "OPENRUNE_DB_PORT" to "5433",
                "OPENRUNE_DB_NAME" to "env_db",
                "OPENRUNE_DB_USER" to "env-user",
                "OPENRUNE_DB_PASSWORD" to "env-password",
                "OPENRUNE_HTTP_TRUST_PROXY" to "true",
                "OPENRUNE_SESSIONS_TTL_MS" to "90000",
            )

        val config = CentralConfig.load(missing, required = false, env = env)

        assertEquals("from-env", config.serverName)
        assertEquals("jdbc:postgresql://env-host:5433/env_db", config.resolvedJdbcUrl())
        assertEquals("env-user", config.resolvedDbUser())
        assertEquals("env-password", config.resolvedDbPassword())
        assertTrue(config.http.trustProxy)
        assertEquals(90_000L, config.session.ttlMs)
    }

    @Test
    fun `jdbc url and credentials apply from the environment`() {
        val missing = createTempDirectory("central-config-test").resolve("absent.yaml")
        val url = "jdbc:postgresql://env-host:5432/env_db"
        val env =
            mapOf(
                "OPENRUNE_JDBC_URL" to url,
                "OPENRUNE_DB_USER" to "env-user",
                "OPENRUNE_DB_PASSWORD" to "env-password",
            )

        val config = CentralConfig.load(missing, required = false, env = env)

        assertEquals(url, config.resolvedJdbcUrl())
        assertEquals("env-user", config.resolvedDbUser())
        assertEquals("env-password", config.resolvedDbPassword())
    }

    @Test
    fun `sign-in and https variables fill what the file leaves out`() {
        val file =
            writeConfig(
                """
                openrune:
                  http:
                    tls:
                      port: 8443
                  signIn:
                    devAccount: from-file
                """.trimIndent(),
            )
        val env =
            mapOf(
                "OPENRUNE_HTTP_TLS_PORT" to "9443",
                "OPENRUNE_HTTP_TLS_KEYSTORE" to "env.p12",
                "OPENRUNE_HTTP_TLS_KEYSTORE_PASSWORD" to "env-password",
                "OPENRUNE_SIGN_IN_TOKEN_SECRET" to "env-secret",
                "OPENRUNE_SIGN_IN_DEV_ACCOUNT" to "from-env",
            )

        val config = CentralConfig.load(file, required = true, env = env)

        assertEquals(TlsConfig(8443, "env.p12", "env-password"), config.http.tls)
        assertEquals(SignInConfig("env-secret", "from-file"), config.signIn)
    }

    @Test
    fun `the file wins and the environment fills the keys it leaves out`() {
        val file =
            writeConfig(
                """
                openrune:
                  serverName: from-file
                  database:
                    host: file-host
                    name: file_db
                """.trimIndent(),
            )
        val env =
            mapOf(
                "OPENRUNE_SERVER_NAME" to "from-env",
                "OPENRUNE_DB_HOST" to "env-host",
                "OPENRUNE_DB_PASSWORD" to "env-password",
                "OPENRUNE_HTTP_PORT" to "9090",
            )

        val config = CentralConfig.load(file, required = true, env = env)

        assertEquals("from-file", config.serverName)
        assertEquals("jdbc:postgresql://file-host:5432/file_db", config.resolvedJdbcUrl())
        assertEquals("env-password", config.resolvedDbPassword())
        assertEquals(9090, config.http.port)
    }

    @Test
    fun `database credentials in the file win over the environment with a jdbc url`() {
        val file =
            writeConfig(
                """
                openrune:
                  jdbc:
                    url: 'jdbc:postgresql://127.0.0.1:5432/openrune_central'
                  database:
                    user: file-user
                    password: file-password
                """.trimIndent(),
            )
        val env = mapOf("OPENRUNE_DB_USER" to "env-user", "OPENRUNE_DB_PASSWORD" to "env-password")

        val config = CentralConfig.load(file, required = true, env = env)

        assertEquals("file-user", config.resolvedDbUser())
        assertEquals("file-password", config.resolvedDbPassword())
    }

    @Test
    fun `blank environment variables are ignored`() {
        val missing = createTempDirectory("central-config-test").resolve("absent.yaml")
        val env = mapOf("OPENRUNE_DB_PORT" to "", "OPENRUNE_SERVER_NAME" to " ")

        val config = CentralConfig.load(missing, required = false, env = env)

        assertEquals(5432, config.database.port)
        assertEquals("OpenRune", config.serverName)
    }
}
