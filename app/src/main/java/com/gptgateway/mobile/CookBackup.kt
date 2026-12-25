package com.gptgateway.mobile

import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * COOK is a portable, passphrase-encrypted backup of the app's OAuth session.
 * It deliberately does not export browser cookies or raw session state.
 */
object CookBackup {
    private const val MAGIC = "GPTGATEWAY-COOK-1"
    private const val ITERATIONS = 310_000
    private const val KEY_BITS = 256

    fun encrypt(sessionJson: String, passphrase: CharArray): ByteArray {
        require(passphrase.size >= 10) { "备份密码至少需要 10 个字符。" }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val key = derive(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(MAGIC.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(sessionJson.toByteArray(Charsets.UTF_8))
        val payload = salt + nonce + encrypted
        return (MAGIC + "\n" + Base64.encodeToString(payload, Base64.NO_WRAP)).toByteArray(Charsets.UTF_8)
    }

    fun decrypt(file: ByteArray, passphrase: CharArray): String {
        require(passphrase.size >= 10) { "备份密码至少需要 10 个字符。" }
        val text = String(file, Charsets.UTF_8)
        val split = text.indexOf('\n')
        require(split > 0 && text.substring(0, split) == MAGIC) { "不是有效的 COOK 备份文件。" }
        val payload = Base64.decode(text.substring(split + 1).trim(), Base64.NO_WRAP)
        require(payload.size > 44) { "COOK 备份文件已损坏或不完整。" }
        val salt = payload.copyOfRange(0, 16)
        val nonce = payload.copyOfRange(16, 28)
        val encrypted = payload.copyOfRange(28, payload.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, derive(passphrase, salt), GCMParameterSpec(128, nonce))
        cipher.updateAAD(MAGIC.toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun derive(passphrase: CharArray, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, ITERATIONS, KEY_BITS)
        return try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
