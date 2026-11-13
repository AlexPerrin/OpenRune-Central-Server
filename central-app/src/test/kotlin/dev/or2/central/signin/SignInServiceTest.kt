package dev.or2.central.signin

import dev.or2.central.auth.CompositePasswordHasher
import dev.or2.central.config.SignInConfig
import dev.or2.central.db.repositories.AccountRepository
import dev.or2.central.http.signInRoutes
import io.ktor.http.formUrlEncode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import java.lang.reflect.Proxy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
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
import kotlinx.coroutines.runBlocking

class SignInServiceTest {
    private val secret = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val hasher = CompositePasswordHasher("bcrypt", 4)
    private val passwordHash = hasher.hash("right")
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
                    "getString" ->
                        when (args[0]) {
                            "username" -> row!!.value
                            "password_hash" -> passwordHash
                            else -> ""
                        }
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

    private fun service(tokenSecret: String = secret, names: Map<Long, String> = this.names, devAccount: String = "") =
        SignInService(SignInConfig(tokenSecret, devAccount), accounts(names), hasher)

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

    private val http = HttpClient.newHttpClient()

    private fun served(signIn: SignInService, test: (ask: (redirects: List<String>, posted: Boolean) -> HttpResponse<String>) -> Unit) {
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { routing { signInRoutes(signIn) } }.start()
        try {
            val auth = "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().first().port }}/oauth2/auth"
            test { redirects, posted ->
                val named = redirects.map { "redirect_uri" to it } + ("state" to "s1")
                val form = (named + ("username" to "tester") + ("password" to "right")).formUrlEncode()
                val request =
                    if (posted) {
                        HttpRequest.newBuilder(URI(auth))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString(form))
                    } else {
                        HttpRequest.newBuilder(URI(auth + "?" + named.formUrlEncode()))
                    }
                http.send(request.build(), HttpResponse.BodyHandlers.ofString())
            }
        } finally {
            server.stop(0, 0)
        }
    }

    private val app = "app.runelight.client:/oauth2redirect"
    private val registered = listOf(app, "com.jagex.mobilesdk.android.osrs:/oauth2redirect", "http://127.0.0.1/cb")

    private fun assertCodeSentTo(redirect: String, signIn: SignInService, answer: HttpResponse<String>) {
        assertEquals(302, answer.statusCode())
        val location = answer.headers().firstValue("Location").get()
        val code = location.removePrefix("$redirect?code=").removeSuffix("&state=s1")
        assertEquals("$redirect?code=$code&state=s1", location)
        assertEquals(SignedIn("tester", null), signIn.redeemCode(code, null))
    }

    @Test
    fun `a registered address gets the form, then the code`() {
        val signIn = service()
        served(signIn) { ask ->
            for (redirect in registered) {
                val form = ask(listOf(redirect), false)
                assertEquals(200, form.statusCode())
                assertTrue("""name="redirect_uri" value="$redirect"""" in form.body())
                assertCodeSentTo(redirect, signIn, ask(listOf(redirect), true))
            }
            assertCodeSentTo(app, signIn, ask(listOf(app, "https://evil.example/cb"), true))
        }
        val dev = service(devAccount = "tester")
        served(dev) { ask -> for (redirect in registered) assertCodeSentTo(redirect, dev, ask(listOf(redirect), false)) }
    }

    @Test
    fun `any other address is refused before the form and gets no code`() {
        val near =
            registered.flatMap {
                listOf("$it/", "$it?next=https://evil.example", "$it.evil.example", "$it@evil.example", "$it#", " $it", it.dropLast(1), it.uppercase(), "https://evil.example/$it")
            }
        val others = near + listOf("", "https://evil.example/cb", "//evil.example", "http://127.0.0.1:8080/cb", "http://localhost/cb", "https://127.0.0.1/cb", "app.runelight.client:/other")
        for (signIn in listOf(service(), service(devAccount = "tester"))) {
            served(signIn) { ask ->
                for (redirects in others.map { listOf(it) } + listOf(emptyList(), listOf("https://evil.example/cb", app))) {
                    for (posted in listOf(false, true)) {
                        val answer = ask(redirects, posted)
                        assertEquals(400, answer.statusCode(), "$redirects")
                        assertTrue(answer.headers().firstValue("Location").isEmpty)
                        assertEquals("redirect_uri is not registered", answer.body())
                    }
                }
            }
        }
    }
}
