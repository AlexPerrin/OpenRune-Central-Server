package dev.or2.central.auth

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The fixed hashes were made with PHP 8.2 `password_hash`, so they do not depend on this hasher. */
class PasswordHasherTest {
    private val hasher = CompositePasswordHasher("bcrypt", bcryptCost = 4)

    @Test
    fun `verifies argon2id hashes`() {
        assertVerifies("\$argon2id\$v=19\$m=65536,t=4,p=1\$Mlk1eDZvZ1k3YzE0ekxzMA\$eaxNb4t2xf/rqjxvyxWCeveaaNSwcf9a07Ac2poei8A")
    }

    @Test
    fun `still verifies argon2i hashes`() {
        assertVerifies("\$argon2i\$v=19\$m=65536,t=4,p=1\$N2cxcy9RdUxqUzhDcFk5ag\$34z5D+Y/mEWESxFbasqlDzsZ9R6jQEnPoKqiXGQeMJY")
    }

    @Test
    fun `still verifies its own argon2 hashes`() {
        val argon2 = CompositePasswordHasher("argon2", bcryptCost = 4, argon2Iterations = 1, argon2MemoryKib = 1024)

        assertVerifies(argon2.hash(PASSWORD))
    }

    @Test
    fun `refuses a malformed argon2id hash`() {
        assertFalse(hasher.verify("\$argon2id\$v=19\$m=65536,t=4,p=1\$broken", PASSWORD))
    }

    private fun assertVerifies(hash: String) {
        assertTrue(hasher.verify(hash, PASSWORD), "correct password for $hash")
        assertFalse(hasher.verify(hash, "passw0rd!"), "wrong password for $hash")
    }

    private companion object {
        private const val PASSWORD = "Passw0rd!"
    }
}
