package com.example

import com.example.crypto.DocumentMetadataPayload
import com.example.crypto.PasswordPayload
import com.example.crypto.VaultCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.AEADBadTagException

@RunWith(RobolectricTestRunner::class)
class VaultCryptoTest {

    @Test
    fun `wrap and unwrap DEK with master password and recovery key`() {
        val dek = VaultCrypto.generateDek()
        val salt = VaultCrypto.generateSaltBase64()
        val masterKek = VaultCrypto.deriveKek("MyStrongMaster@123", salt)
        val wrappedMaster = VaultCrypto.wrapDek(dek, masterKek)

        val recoveryKey = VaultCrypto.generateRecoveryKey()
        val recoveryKek = VaultCrypto.deriveKek(VaultCrypto.normalizeRecoveryKey(recoveryKey), salt)
        val wrappedRecovery = VaultCrypto.wrapDek(dek, recoveryKek)

        val unwrappedFromMaster = VaultCrypto.unwrapDek(wrappedMaster, masterKek)
        val unwrappedFromRecovery = VaultCrypto.unwrapDek(wrappedRecovery, recoveryKek)

        assertArrayEquals(dek.encoded, unwrappedFromMaster.encoded)
        assertArrayEquals(dek.encoded, unwrappedFromRecovery.encoded)

        val wrongKek = VaultCrypto.deriveKek("WrongPassword999", salt)
        assertThrows(AEADBadTagException::class.java) {
            VaultCrypto.unwrapDek(wrappedMaster, wrongKek)
        }
    }

    @Test
    fun `encrypt and decrypt password payload and binary document bytes`() {
        val dek = VaultCrypto.generateDek()
        val payload = PasswordPayload(
            title = "Instagram",
            username = "aarav.sharma",
            password = "S3cur3!Vault#Password",
            note = "Personal handle"
        )
        val blob1 = VaultCrypto.encryptPasswordPayload(payload, dek)
        val blob2 = VaultCrypto.encryptPasswordPayload(payload, dek)

        // Fresh 12-byte IV ensures unique ciphertext even for identical payloads
        assertNotEquals(blob1.ivBase64, blob2.ivBase64)
        assertNotEquals(blob1.ciphertextBase64, blob2.ciphertextBase64)

        val decrypted = VaultCrypto.decryptPasswordPayload(blob1.ciphertextBase64, blob1.ivBase64, dek)
        assertEquals(payload, decrypted)

        val fakeImageBytes = byteArrayOf(1, 2, 3, 4, 42, 99, -12, 127)
        val imgBlob = VaultCrypto.encryptBytes(fakeImageBytes, dek)
        val decryptedBytes = VaultCrypto.decryptBytes(imgBlob.ciphertextBase64, imgBlob.ivBase64, dek)
        assertArrayEquals(fakeImageBytes, decryptedBytes)

        val docMeta = DocumentMetadataPayload("Aadhaar Card", "XXXX-XXXX-4321", "Front side")
        val metaBlob = VaultCrypto.encryptDocumentMetadata(docMeta, dek)
        assertEquals(
            docMeta,
            VaultCrypto.decryptDocumentMetadata(metaBlob.ciphertextBase64, metaBlob.ivBase64, dek)
        )
    }
}
