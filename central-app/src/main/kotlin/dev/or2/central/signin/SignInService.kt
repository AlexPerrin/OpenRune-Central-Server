package dev.or2.central.signin

import dev.or2.central.account.AccountNameAuthPolicy
import dev.or2.central.account.AccountNameWorldLinkPrecheck
import dev.or2.central.account.AccountNameWorldLinkPrecheckResult
import dev.or2.central.auth.PasswordHasher
import dev.or2.central.config.SignInConfig
import dev.or2.central.db.repositories.AccountRepository
import dev.or2.central.util.constantTimeEquals
import dev.or2.central.util.sha256
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

data class SignedIn(
    val account: String,
    val nonce: String?,
)

class SignInService(
    config: SignInConfig,
    private val accounts: AccountRepository,
    private val passwordHasher: PasswordHasher,
    private val badWordRoots: () -> Set<String> = { emptySet() },
) {
    private val devAccount: String = config.devAccount.trim()
    private val key = SecretKeySpec(Base64.getDecoder().decode(config.tokenSecret.trim()), "HmacSHA256")
    private val random = SecureRandom()
    private val codes = ConcurrentHashMap<String, Code>()

    private class Code(
        val account: String,
        val nonce: String?,
        val challenge: String?,
        val issuedAt: Long,
    )

    private enum class Kind(val ttlSeconds: Long) {
        ACCESS(ACCESS_TOKEN_TTL_SECONDS),
        REFRESH(SAVED_TTL_SECONDS),
        SESSION(SAVED_TTL_SECONDS),
    }

    fun devAccount(): String? {
        if (devAccount.isEmpty()) return null
        if (accounts.findByUsername(devAccount) == null) accounts.insertIfAbsent(devAccount, "", System.currentTimeMillis())
        return devAccount
    }

    fun checkPassword(username: String, password: String): String? {
        if (password.isBlank() || password.length > 256) return null
        val pre = AccountNameWorldLinkPrecheck.evaluateRawUsernameForLogin(username, badWordRoots())
        val canonical = (pre as? AccountNameWorldLinkPrecheckResult.Ok)?.canonical ?: return null
        val loginKey = canonical.lowercase()
        var account = accounts.findByUsername(loginKey)
        var registered = false
        if (account == null) {
            val ck = AccountNameAuthPolicy.collisionKey(canonical)
            if (ck.isNotEmpty() && accounts.collisionKeyTaken(ck)) return null
            registered = accounts.insertIfAbsent(canonical, passwordHasher.hash(password), System.currentTimeMillis())
            account = accounts.findByUsername(loginKey) ?: return null
        }
        return account.username.takeIf { registered || passwordHasher.verify(account.passwordHash, password) }
    }

    fun issueCode(account: String, nonce: String?, challenge: String?): String {
        val now = epochSeconds()
        codes.values.removeIf { now - it.issuedAt > CODE_TTL_SECONDS }
        return randomId().also { codes[it] = Code(account, nonce, challenge, now) }
    }

    fun redeemCode(code: String, verifier: String?): SignedIn? {
        val entry = codes.remove(code) ?: return null
        if (epochSeconds() - entry.issuedAt > CODE_TTL_SECONDS) return null
        if (entry.challenge != null && (verifier == null || b64(sha256(verifier.toByteArray())) != entry.challenge)) return null
        return SignedIn(entry.account, entry.nonce)
    }

    fun issueRefreshToken(account: String): String? = issue(Kind.REFRESH, account)

    fun refreshAccount(token: String): String? = accountOf(Kind.REFRESH, token)

    fun issueAccessToken(account: String): String? = issue(Kind.ACCESS, account)

    fun accessAccount(token: String): String? = accountOf(Kind.ACCESS, token)

    fun idToken(issuer: String, audience: String, signedIn: SignedIn): String {
        val now = epochSeconds()
        val claims =
            buildJsonObject {
                put("iss", issuer)
                put("sub", signedIn.account)
                put("aud", audience)
                put("exp", now + ID_TOKEN_TTL_SECONDS)
                put("iat", now)
                put("login_provider", "jagex")
                put("nickname", signedIn.account)
                signedIn.nonce?.let { put("nonce", it) }
            }
        val header = buildJsonObject {
            put("alg", "HS256")
            put("typ", "JWT")
        }
        val body = b64(header.toString().toByteArray()) + "." + b64(claims.toString().toByteArray())
        return body + "." + b64(sign(body))
    }

    fun openSession(idToken: String): String? = idTokenAccount(idToken)?.let { issue(Kind.SESSION, it) }

    fun sessionAccount(sessionId: String): String? = accountOf(Kind.SESSION, sessionId)

    fun mintLoginToken(account: String): String {
        val body = "$account.${epochSeconds() + LOGIN_TOKEN_TTL_SECONDS}"
        return body + "." + b64(sign(body))
    }

    private fun issue(kind: Kind, account: String): String? {
        val row = accounts.findByUsername(account) ?: return null
        val claim =
            ByteBuffer.allocate(CLAIM_BYTES)
                .putInt((epochSeconds() + kind.ttlSeconds).toInt())
                .putInt(Math.toIntExact(row.id))
                .array()
        return b64(claim + proof(kind, claim, row.username))
    }

    private fun accountOf(kind: Kind, id: String): String? {
        val bytes = decode(id)?.takeIf { it.size == CLAIM_BYTES + PROOF_BYTES } ?: return null
        val claim = bytes.copyOf(CLAIM_BYTES)
        val fields = ByteBuffer.wrap(claim)
        if (Integer.toUnsignedLong(fields.getInt()) <= epochSeconds()) return null
        val account = accounts.findById(fields.getInt().toLong())?.username ?: return null
        return account.takeIf { constantTimeEquals(proof(kind, claim, it), bytes.copyOfRange(CLAIM_BYTES, bytes.size)) }
    }

    private fun proof(kind: Kind, claim: ByteArray, account: String): ByteArray =
        sign(byteArrayOf(kind.ordinal.toByte()) + claim + account.toByteArray()).copyOf(PROOF_BYTES)

    private fun decode(text: String): ByteArray? =
        try {
            Base64.getUrlDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun idTokenAccount(idToken: String): String? {
        val parts = idToken.split('.')
        if (parts.size != 3) return null
        val signature = decode(parts[2]) ?: return null
        if (!constantTimeEquals(sign(parts[0] + "." + parts[1]), signature)) return null
        return try {
            val claims = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(parts[1]))).jsonObject
            claims.getValue("sub").jsonPrimitive.content.takeIf { claims.getValue("exp").jsonPrimitive.long > epochSeconds() }
        } catch (_: Exception) {
            null
        }
    }

    private fun sign(message: String): ByteArray = sign(message.toByteArray())

    private fun sign(message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(key)
            doFinal(message)
        }

    private fun epochSeconds(): Long = System.currentTimeMillis() / 1000

    private fun randomId(): String = b64(ByteArray(16).also(random::nextBytes))

    companion object {
        private const val CODE_TTL_SECONDS = 600L
        const val ACCESS_TOKEN_TTL_SECONDS = 86_400L
        private const val SAVED_TTL_SECONDS = 31_536_000L
        private const val CLAIM_BYTES = 8
        private const val PROOF_BYTES = 10
        private const val ID_TOKEN_TTL_SECONDS = 86_400L
        private const val LOGIN_TOKEN_TTL_SECONDS = 3_600L

        fun accountId(account: String): Long = CRC32().apply { update(account.toByteArray()) }.value and 0x7FFFFFFF

        private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
