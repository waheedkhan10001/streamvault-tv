package com.streamvault.tv.data

import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * PBKDF2-HMAC-SHA256 Master PIN cryptography with legacy SHA-256 verification and
 * transparent upgrade on first valid use (#9).
 */
object PinCrypto {
    const val PBKDF2_PREFIX = "pbkdf2:v1:"
    const val PBKDF2_ITERATIONS = 100_000
    private const val KEY_LENGTH_BITS = 256
    private val PBKDF2_HASH_REGEX = Regex("""^pbkdf2:v1:(\d+):([0-9a-f]{64})$""")
    private val LEGACY_HEX_REGEX = Regex("""^[0-9a-f]{64}$""")

    fun hashPinPbkdf2(pin: String, salt: String, iterations: Int = PBKDF2_ITERATIONS): String {
        val spec = PBEKeySpec(pin.toCharArray(), salt.toByteArray(Charsets.UTF_8), iterations, KEY_LENGTH_BITS)
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val bytes = skf.generateSecret(spec).encoded
        spec.clearPassword()
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "pbkdf2:v1:$iterations:$hex"
    }

    fun hashPinLegacySha256(pin: String, salt: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest("$pin:$salt".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(ab, bb)
    }

    fun isValidPinHash(hash: String): Boolean {
        val clean = hash.trim().lowercase()
        return PBKDF2_HASH_REGEX.matches(clean) || LEGACY_HEX_REGEX.matches(clean)
    }

    /**
     * Verifies [pin] against [storedHash] using [salt].
     * Returns (matched, needsUpgradeToPbkdf2).
     */
    fun verifyPin(pin: String, salt: String, storedHash: String): Pair<Boolean, Boolean> {
        val cleanStored = storedHash.trim().lowercase()
        val pbkdf2Match = PBKDF2_HASH_REGEX.matchEntire(cleanStored)
        if (pbkdf2Match != null) {
            val iters = pbkdf2Match.groupValues[1].toIntOrNull()?.coerceIn(10_000, 500_000) ?: PBKDF2_ITERATIONS
            val computed = hashPinPbkdf2(pin, salt, iters)
            return constantTimeEquals(computed, cleanStored) to false
        }
        if (LEGACY_HEX_REGEX.matches(cleanStored)) {
            val legacy = hashPinLegacySha256(pin, salt)
            val matched = constantTimeEquals(legacy, cleanStored)
            return matched to matched
        }
        return false to false
    }
}
