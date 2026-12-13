package com.kafkasl.phonewhisper

import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object AesGcmCodec {
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    internal fun encrypt(
        key: SecretKey,
        clearText: String,
        cipherFactory: (() -> Cipher)? = null,
    ): String {
        val cipher = cipherFactory?.invoke() ?: Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = requireNotNull(cipher.iv) { "AES-GCM encryption must generate an IV" }
        require(iv.size == IV_BYTES) { "AES-GCM IV must be $IV_BYTES bytes" }
        val encrypted = cipher.doFinal(clearText.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().withoutPadding().encodeToString(iv) + ":" +
            Base64.getEncoder().withoutPadding().encodeToString(encrypted)
    }

    fun decrypt(key: SecretKey, stored: String): String? {
        return try {
            val parts = stored.split(':', limit = 2)
            if (parts.size != 2) return null
            val iv = Base64.getDecoder().decode(parts[0])
            if (iv.size != IV_BYTES) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(Base64.getDecoder().decode(parts[1])), StandardCharsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }
}
