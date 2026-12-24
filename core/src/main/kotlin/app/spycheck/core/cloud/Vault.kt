package app.spycheck.core.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for cloud data. All keys come from a recovery code that is made on the
 * phone and shown to its owner. The server only ever sees [keyId] and the output of [seal].
 */
class Vault private constructor(val code: String) {
    private val root = code.toByteArray(Charsets.US_ASCII)
    private val encryption = SecretKeySpec(hkdf(root, "spycheck encryption v1"), "AES")
    private val names = SecretKeySpec(hkdf(root, "spycheck names v1"), "HmacSHA256")

    /** Lets a phone notice that cloud data belongs to a different recovery code. */
    val keyId: String = hkdf(root, "spycheck key id v1").copyOf(8).toHex()

    /** Compresses and encrypts. [purpose] is authenticated, so data cannot be swapped between uses. */
    fun seal(plain: ByteArray, purpose: String): String {
        val packed = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(plain) } }.toByteArray()
        val nonce = ByteArray(12).also(random::nextBytes)
        val c = cipher(Cipher.ENCRYPT_MODE, nonce, purpose)
        return Base64.getEncoder().encodeToString(byteArrayOf(1) + nonce + c.doFinal(packed))
    }

    /** Throws [GeneralSecurityException] when the data was changed or made with another code. */
    fun open(sealed: String, purpose: String): ByteArray {
        val b = try {
            Base64.getDecoder().decode(sealed)
        } catch (e: IllegalArgumentException) {
            throw GeneralSecurityException("not base64", e)
        }
        if (b.size < 1 + 12 + 16 || b[0] != 1.toByte()) throw GeneralSecurityException("unknown format")
        val packed = cipher(Cipher.DECRYPT_MODE, b.copyOfRange(1, 13), purpose).doFinal(b, 13, b.size - 13)
        return GZIPInputStream(ByteArrayInputStream(packed)).use { it.readBytes() }
    }

    /** A stable name for an item that tells the server nothing about it. */
    fun itemId(collection: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(names) }
        return mac.doFinal("$collection\u0000$key".toByteArray()).toHex()
    }

    private fun cipher(mode: Int, nonce: ByteArray, purpose: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, encryption, GCMParameterSpec(128, nonce))
            updateAAD(purpose.toByteArray())
        }

    /** The code in groups of four, for reading and writing down. */
    val readableCode get() = code.chunked(4).joinToString("-")

    companion object {
        private const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ" // no 0, 1, I or O
        private const val LENGTH = 28 // 27 random characters (135 bits) and one check character
        private val random = SecureRandom()

        fun create(): Vault {
            val body = String(CharArray(LENGTH - 1) { ALPHABET[random.nextInt(ALPHABET.length)] })
            return Vault(body + check(body))
        }

        /** Accepts any spacing and case. Returns null when the code has a typing mistake. */
        fun fromCode(typed: String): Vault? {
            val c = typed.uppercase().filter { it.isLetterOrDigit() }
            if (c.length != LENGTH || c.any { it !in ALPHABET }) return null
            return if (check(c.dropLast(1)) == c.last()) Vault(c) else null
        }

        /** Weighted by position with odd factors, so single slips and most swaps are caught. */
        private fun check(body: String) = ALPHABET[body.withIndex().sumOf { (i, ch) -> ALPHABET.indexOf(ch) * (2 * i + 1) } % 32]

        private fun hkdf(secret: ByteArray, label: String): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
            val prk = mac.doFinal(secret)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            return mac.doFinal(label.toByteArray() + 1)
        }

        private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
    }
}
