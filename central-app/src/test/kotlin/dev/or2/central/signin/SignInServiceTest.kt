package dev.or2.central.signin

import dev.or2.central.auth.CompositePasswordHasher
import dev.or2.central.config.SignInConfig
import dev.or2.central.db.repositories.AccountRepository
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignInServiceTest {
    private val secret = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val names = mapOf(1L to "tester", 2L to "admin", 3L to "abcdefghijkl")

    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(T::class.java)) { _, method, args -> answer(method.name, args ?: emptyArray()) } as T

    private fun accounts(names: Map<Long, String>): AccountRepository {
        fun rows(key: Any?): ResultSet {
            val row = names.entries.singleOrNull { it.key == key || it.value == key }
            return fake { method, args ->
                when (method) {
                    "next" -> row != null
                    "getLong" -> row!!.key
                    "getString" -> if (args[0] == "username") row!!.value else ""
                    else -> null
                }
            }
        }
        fun statement(): PreparedStatement {
            var key: Any? = null
            return fake { method, args ->
                when (method) {
                    "setString", "setLong" -> { key = args[1]; null }
                    "executeQuery" -> rows(key)
                    else -> null
                }
            }
        }
        val connection = fake<Connection> { method, _ -> if (method == "prepareStatement") statement() else null }
        return AccountRepository(fake<DataSource> { _, _ -> connection })
    }

    private fun service(tokenSecret: String = secret, names: Map<Long, String> = this.names) =
        SignInService(SignInConfig(tokenSecret = tokenSecret), accounts(names), CompositePasswordHasher("bcrypt", 4))

    private fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun mac(body: ByteArray) =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(Base64.getDecoder().decode(secret), "HmacSHA256")) }.doFinal(body)

    private fun hmac(body: String) = b64(mac(body.toByteArray()))

    private fun held(kind: Int, expiry: Long, id: Int, name: String): String {
        val claim = ByteBuffer.allocate(8).putInt(expiry.toInt()).putInt(id).array()
        return b64(claim + mac(byteArrayOf(kind.toByte()) + claim + name.toByteArray()).copyOf(10))
    }

    private fun SignInService.idToken(name: String) = idToken("http://127.0.0.1:8080/", "client", SignedIn(name, null))

    private val kinds =
        listOf<Pair<(SignInService, String) -> String?, (SignInService, String) -> String?>>(
            SignInService::issueAccessToken to SignInService::accessAccount,
            SignInService::issueRefreshToken to SignInService::refreshAccount,
            { it: SignInService, name: String -> it.openSession(it.idToken(name)) } to SignInService::sessionAccount,
        )

    @Test
    fun `what a client holds outlives the process that gave it`() {
        for ((issue, read) in kinds) {
            val id = assertNotNull(issue(service(), "tester"))
            repeat(2) { assertEquals("tester", read(service(), id)) }
        }
    }

    @Test
    fun `an id forged, altered, expired or of another account is refused`() {
        for ((kind, held) in kinds.withIndex()) {
            val (issue, read) = held
            val id = assertNotNull(issue(service(), "tester"))
            assertNull(read(service(), assertNotNull(issue(service(Base64.getEncoder().encodeToString(ByteArray(32))), "tester"))))
            val bytes = Base64.getUrlDecoder().decode(id)
            for (at in bytes.indices) {
                assertNull(read(service(), b64(bytes.copyOf().also { it[at] = (it[at] + 1).toByte() })))
            }
            assertNull(read(service(), b64(bytes.copyOf(bytes.size - 1))))
            assertNull(read(service(), ""))
            assertNull(read(service(), "not an id"))
            assertEquals("tester", read(service(), held(kind, epochSeconds() + 100, 1, "tester")))
            assertNull(read(service(), held(kind, epochSeconds() - 1, 1, "tester")))
            assertNull(read(service(names = mapOf(1L to "another")), id))
            assertNull(read(service(names = emptyMap()), id))
            assertNull(issue(service(), "nobody"))
        }
    }

    @Test
    fun `one kind is never taken for another`() {
        val signIn = service()
        val ids = kinds.map { (issue, _) -> assertNotNull(issue(signIn, "tester")) }
        val tokens = listOf(signIn.idToken("tester"), signIn.mintLoginToken("tester"))
        for ((kind, held) in kinds.withIndex()) {
            for (other in ids - ids[kind] + tokens) assertNull(held.second(signIn, other))
        }
        for (other in ids + tokens.last()) assertNull(signIn.openSession(other))
    }

    private fun epochSeconds() = System.currentTimeMillis() / 1000

    @Test
    fun `login token is the compact form the game verifies`() {
        val before = epochSeconds()
        val token = service().mintLoginToken("abcdefghijkl")
        assertTrue(token.length <= 67)
        val body = token.substringBeforeLast('.')
        assertEquals("abcdefghijkl", body.substringBefore('.'))
        assertTrue(body.substringAfter('.').toLong() - 3600 in before..epochSeconds())
        assertEquals(hmac(body), token.substringAfterLast('.'))
    }

    @Test
    fun `a code is single use and bound to its PKCE challenge`() {
        val signIn = service()
        val verifier = "verifier-123"
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val code = signIn.issueCode("tester", "n1", challenge)
        assertNull(signIn.redeemCode(code, "wrong"))
        val again = signIn.issueCode("tester", "n1", challenge)
        assertEquals(SignedIn("tester", "n1"), signIn.redeemCode(again, verifier))
        assertNull(signIn.redeemCode(again, verifier))
        assertNull(signIn.redeemCode("unknown", verifier))
    }

    @Test
    fun `a session opens only for an id token Central signed and not expired`() {
        val signIn = service()
        val idToken = signIn.idToken("http://127.0.0.1:8080/", "client", SignedIn("tester", "n1"))
        val session = assertNotNull(signIn.openSession(idToken))
        assertEquals("tester", signIn.sessionAccount(session))
        val longest = assertNotNull(signIn.openSession(signIn.idToken("abcdefghijkl")))
        assertTrue(signIn.mintLoginToken("abcdefghijkl").length + longest.length <= 92)

        val forged = service(Base64.getEncoder().encodeToString(ByteArray(32))).idToken("x", "client", SignedIn("tester", null))
        assertNull(signIn.openSession(forged))
        val parts = idToken.split('.')
        val altered = parts[0] + "." + b64("""{"sub":"admin","exp":${epochSeconds() + 100}}""".toByteArray()) + "." + parts[2]
        assertNull(signIn.openSession(altered))
        val expired = parts[0] + "." + b64("""{"sub":"tester","exp":${epochSeconds() - 1}}""".toByteArray())
        assertNull(signIn.openSession(expired + "." + hmac(expired)))
    }
}
