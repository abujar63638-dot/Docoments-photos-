package com.example.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class AppLanguage {
    HINGLISH,
    ENGLISH,
    HINDI;

    companion object {
        fun fromRaw(raw: String?): AppLanguage =
            entries.firstOrNull { it.name == raw } ?: HINGLISH
    }
}

enum class PasswordCategory {
    EMAIL,
    INSTAGRAM,
    FACEBOOK,
    OTHER;

    companion object {
        fun fromRaw(raw: String?): PasswordCategory =
            entries.firstOrNull { it.name == raw } ?: OTHER
    }
}

enum class DocumentCategory {
    AADHAAR,
    PAN,
    PROPERTY,
    OTHER;

    companion object {
        fun fromRaw(raw: String?): DocumentCategory =
            entries.firstOrNull { it.name == raw } ?: OTHER
    }
}

enum class PlanTier {
    FREE,
    PRO,
    FAMILY;

    companion object {
        fun fromRaw(raw: String?): PlanTier =
            entries.firstOrNull { it.name == raw } ?: FREE
    }
}

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val mobileNumber: String? = null,
    val language: String = AppLanguage.HINGLISH.name,
    val kdfSaltBase64: String = "",
    val wrappedDekByMaster: String = "",
    val wrappedDekByRecovery: String = "",
    val pinSaltBase64: String? = null,
    val wrappedDekByPin: String? = null,
    val dpdpConsentAccepted: Boolean = false,
    val biometricEnabled: Boolean = false,
    val planTier: String = PlanTier.FREE.name,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class EncryptedPasswordEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val category: String = PasswordCategory.OTHER.name,
    val encryptedPayload: String = "",
    val ivBase64: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class EncryptedDocumentEntry(
    @DocumentId val id: String = "",
    val userId: String = "",
    val category: String = DocumentCategory.OTHER.name,
    val encryptedMetadata: String = "",
    val metadataIvBase64: String = "",
    val encryptedImageBase64: String = "",
    val imageIvBase64: String = "",
    val expiryEpochMillis: Long? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

data class PasswordItem(
    val id: String,
    val category: PasswordCategory,
    val title: String,
    val username: String,
    val password: String,
    val note: String,
    val createdAt: Timestamp?,
    val updatedAt: Timestamp?
)

data class DocumentItem(
    val id: String,
    val category: DocumentCategory,
    val title: String,
    val docNumber: String,
    val note: String,
    val imageBytes: ByteArray,
    val expiryEpochMillis: Long?,
    val createdAt: Timestamp?,
    val updatedAt: Timestamp?
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DocumentItem) return false
        return id == other.id &&
            category == other.category &&
            title == other.title &&
            docNumber == other.docNumber &&
            note == other.note &&
            imageBytes.contentEquals(other.imageBytes) &&
            expiryEpochMillis == other.expiryEpochMillis
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + category.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + docNumber.hashCode()
        result = 31 * result + note.hashCode()
        result = 31 * result + imageBytes.contentHashCode()
        result = 31 * result + (expiryEpochMillis?.hashCode() ?: 0)
        return result
    }
}
