package com.example.crypto

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class EncryptedBlob(
    val ciphertextBase64: String,
    val ivBase64: String
)

data class PasswordPayload(
    val title: String,
    val username: String,
    val password: String,
    val note: String
)

data class DocumentMetadataPayload(
    val title: String,
    val docNumber: String,
    val note: String
)

object VaultCrypto {
    private const val AES_MODE = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12
    private const val SALT_BYTES = 16
    private const val KEY_BITS = 256
    private const val PBKDF2_ALGO = "PBKDF2WithHmacSHA256"
    private const val PBKDF2_ITERATIONS = 100_000
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val BIOMETRIC_KEY_ALIAS_PREFIX = "doc_privacy_bio_dek_"

    private val secureRandom = SecureRandom()
    private val recoveryAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray()
    private val passwordAlphabet =
        "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%&*".toCharArray()

    fun generateDek(): SecretKey {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return SecretKeySpec(bytes, "AES")
    }

    fun generateSaltBase64(): String {
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        return Base64.encodeToString(salt, Base64.NO_WRAP)
    }

    fun generateRecoveryKey(): String {
        val sb = StringBuilder()
        for (i in 0 until 24) {
            if (i > 0 && i % 4 == 0) sb.append('-')
            sb.append(recoveryAlphabet[secureRandom.nextInt(recoveryAlphabet.size)])
        }
        return sb.toString()
    }

    fun normalizeRecoveryKey(input: String): String {
        return input.trim().uppercase().replace("-", "").replace(" ", "")
    }

    fun generateStrongPassword(length: Int = 16): String {
        val sb = StringBuilder(length)
        repeat(length) {
            sb.append(passwordAlphabet[secureRandom.nextInt(passwordAlphabet.size)])
        }
        return sb.toString()
    }

    fun deriveKek(secret: String, saltBase64: String): SecretKey {
        val salt = Base64.decode(saltBase64, Base64.NO_WRAP)
        val spec = PBEKeySpec(secret.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        val factory = SecretKeyFactory.getInstance(PBKDF2_ALGO)
        val keyBytes = factory.generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(keyBytes, "AES")
    }

    fun wrapDek(dek: SecretKey, kek: SecretKey): String {
        val blob = encryptBytes(dek.encoded, kek)
        // Store compact IV.CIPHERTEXT string
        return "${blob.ivBase64}.${blob.ciphertextBase64}"
    }

    fun unwrapDek(wrapped: String, kek: SecretKey): SecretKey {
        val parts = wrapped.split(".", limit = 2)
        require(parts.size == 2) { "Invalid wrapped key format" }
        val dekBytes = decryptBytes(
            ciphertextBase64 = parts[1],
            ivBase64 = parts[0],
            key = kek
        )
        return SecretKeySpec(dekBytes, "AES")
    }

    fun encryptString(plaintext: String, key: SecretKey): EncryptedBlob {
        return encryptBytes(plaintext.toByteArray(Charsets.UTF_8), key)
    }

    fun decryptString(ciphertextBase64: String, ivBase64: String, key: SecretKey): String {
        val plainBytes = decryptBytes(ciphertextBase64, ivBase64, key)
        return plainBytes.toString(Charsets.UTF_8)
    }

    fun encryptBytes(plainBytes: ByteArray, key: SecretKey): EncryptedBlob {
        val iv = ByteArray(IV_BYTES)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance(AES_MODE)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val cipherBytes = cipher.doFinal(plainBytes)
        return EncryptedBlob(
            ciphertextBase64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP),
            ivBase64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        )
    }

    fun decryptBytes(ciphertextBase64: String, ivBase64: String, key: SecretKey): ByteArray {
        val iv = Base64.decode(ivBase64, Base64.NO_WRAP)
        val cipherBytes = Base64.decode(ciphertextBase64, Base64.NO_WRAP)
        val cipher = Cipher.getInstance(AES_MODE)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(cipherBytes)
    }

    fun encryptPasswordPayload(payload: PasswordPayload, dek: SecretKey): EncryptedBlob {
        val json = JSONObject().apply {
            put("title", payload.title)
            put("username", payload.username)
            put("password", payload.password)
            put("note", payload.note)
        }.toString()
        return encryptString(json, dek)
    }

    fun decryptPasswordPayload(ciphertextBase64: String, ivBase64: String, dek: SecretKey): PasswordPayload {
        val json = JSONObject(decryptString(ciphertextBase64, ivBase64, dek))
        return PasswordPayload(
            title = json.optString("title", ""),
            username = json.optString("username", ""),
            password = json.optString("password", ""),
            note = json.optString("note", "")
        )
    }

    fun encryptDocumentMetadata(payload: DocumentMetadataPayload, dek: SecretKey): EncryptedBlob {
        val json = JSONObject().apply {
            put("title", payload.title)
            put("docNumber", payload.docNumber)
            put("note", payload.note)
        }.toString()
        return encryptString(json, dek)
    }

    fun decryptDocumentMetadata(
        ciphertextBase64: String,
        ivBase64: String,
        dek: SecretKey
    ): DocumentMetadataPayload {
        val json = JSONObject(decryptString(ciphertextBase64, ivBase64, dek))
        return DocumentMetadataPayload(
            title = json.optString("title", ""),
            docNumber = json.optString("docNumber", ""),
            note = json.optString("note", "")
        )
    }

    /**
     * Wraps the in-memory DEK with an Android Keystore hardware-backed AES key
     * so BiometricPrompt unlock can restore the DEK locally without storing plaintext DEK.
     */
    fun sealDekWithKeystore(uid: String, dek: SecretKey): String? {
        return try {
            val alias = "$BIOMETRIC_KEY_ALIAS_PREFIX$uid"
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val ksKey = if (keyStore.containsAlias(alias)) {
                (keyStore.getEntry(alias, null) as KeyStore.SecretKeyEntry).secretKey
            } else {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                generator.init(
                    KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
                generator.generateKey()
            }
            val cipher = Cipher.getInstance(AES_MODE)
            cipher.init(Cipher.ENCRYPT_MODE, ksKey)
            val encrypted = cipher.doFinal(dek.encoded)
            val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
            "$ivB64.$ctB64"
        } catch (_: Exception) {
            null
        }
    }

    fun unsealDekWithKeystore(uid: String, sealed: String): SecretKey? {
        return try {
            val parts = sealed.split(".", limit = 2)
            if (parts.size != 2) return null
            val alias = "$BIOMETRIC_KEY_ALIAS_PREFIX$uid"
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val entry = keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry ?: return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ct = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(AES_MODE)
            cipher.init(Cipher.DECRYPT_MODE, entry.secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val dekBytes = cipher.doFinal(ct)
            SecretKeySpec(dekBytes, "AES")
        } catch (_: Exception) {
            null
        }
    }

    fun deleteKeystoreKey(uid: String) {
        try {
            val alias = "$BIOMETRIC_KEY_ALIAS_PREFIX$uid"
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        } catch (_: Exception) {
            // Ignore cleanup errors
        }
    }

    /**
     * Reads and downscales a photo Uri into compressed JPEG bytes (< ~480 KB)
     * so the AES-256-GCM Base64 payload fits safely inside a 1MB Firestore document.
     */
    fun compressImageUri(context: Context, uri: Uri): ByteArray? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val maxDim = 1280
            var sampleSize = 1
            while (boundsOpts.outWidth / sampleSize > maxDim * 2 ||
                boundsOpts.outHeight / sampleSize > maxDim * 2
            ) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return null

            val ratio = minOf(
                maxDim.toFloat() / decoded.width.coerceAtLeast(1),
                maxDim.toFloat() / decoded.height.coerceAtLeast(1),
                1f
            )
            val scaled = if (ratio < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * ratio).toInt().coerceAtLeast(1),
                    (decoded.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                decoded
            }

            var quality = 78
            var resultBytes: ByteArray
            do {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                resultBytes = out.toByteArray()
                quality -= 12
            } while (resultBytes.size > 450_000 && quality >= 30)

            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
            resultBytes
        } catch (_: Exception) {
            null
        }
    }
}
