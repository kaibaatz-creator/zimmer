package de.zimmerkamera

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Gleiches Verfahren wie auf der Webseite, damit beide zusammenpassen. */
class Crypto(code: String) {
    val camId: String
    private val key: SecretKeySpec

    init {
        val spec = PBEKeySpec(code.toCharArray(), "zimmerkamera-v1".toByteArray(), 200000, 512)
        val bits = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        camId = "zk" + bits.take(16).joinToString("") { "%02x".format(it) }
        key = SecretKeySpec(bits.copyOfRange(32, 64), "AES")
    }

    fun seal(src: String, dst: String, text: String): String {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        return Base64.getEncoder().encodeToString(iv + cipher(Cipher.ENCRYPT_MODE, iv, src, dst).doFinal(text.toByteArray()))
    }

    fun open(src: String, dst: String, data: String): String {
        val all = Base64.getDecoder().decode(data)
        return String(cipher(Cipher.DECRYPT_MODE, all.copyOf(12), src, dst).doFinal(all, 12, all.size - 12))
    }

    private fun cipher(mode: Int, iv: ByteArray, src: String, dst: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, iv))
        updateAAD("$src>$dst".toByteArray())
    }

    companion object {
        private val random = SecureRandom()
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        fun newCode() = String(CharArray(12) { ALPHABET[random.nextInt(32)] })
        fun hex(n: Int) = ByteArray(n).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}
