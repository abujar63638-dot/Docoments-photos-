package com.example.data

import android.content.Context
import com.example.R
import com.example.model.AppLanguage
import com.example.model.DocumentCategory
import com.example.model.EncryptedDocumentEntry
import com.example.model.EncryptedPasswordEntry
import com.example.model.PasswordCategory
import com.example.model.PlanTier
import com.example.model.UserProfile
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class VaultRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing vault.")
    }

    fun observeProfile(userId: String): Flow<UserProfile?> = flow {
        require(userId.isNotBlank()) { "User ID must not be blank" }
        val path = "users/$userId"
        emitAll(
            db.collection("users").document(userId)
                .snapshots()
                .map { snapshot ->
                    if (snapshot.exists()) {
                        snapshot.toObject(
                            UserProfile::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                        )
                    } else {
                        null
                    }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.GET, path)
                    }
                    throw error
                }
        )
    }

    fun observeEncryptedPasswords(userId: String): Flow<List<EncryptedPasswordEntry>> = flow {
        require(userId.isNotBlank()) { "User ID must not be blank" }
        val path = "users/$userId/password_entries"
        emitAll(
            db.collection("users").document(userId).collection("password_entries")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        EncryptedPasswordEntry::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeEncryptedDocuments(userId: String): Flow<List<EncryptedDocumentEntry>> = flow {
        require(userId.isNotBlank()) { "User ID must not be blank" }
        val path = "users/$userId/document_entries"
        emitAll(
            db.collection("users").document(userId).collection("document_entries")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        EncryptedDocumentEntry::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == userId) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun createUserProfile(
        displayName: String,
        mobileNumber: String?,
        language: AppLanguage,
        kdfSaltBase64: String,
        wrappedDekByMaster: String,
        wrappedDekByRecovery: String,
        pinSaltBase64: String?,
        wrappedDekByPin: String?,
        biometricEnabled: Boolean
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}"
        return try {
            val uid = requireUserId()
            val cleanName = displayName.trim().take(80).ifEmpty { "Vault User" }
            val cleanMobile = mobileNumber?.trim()?.take(20)?.takeIf { it.length >= 7 }
            val docRef = db.collection("users").document(uid)
            docPath = docRef.path

            val payload = mapOf(
                "userId" to uid,
                "displayName" to cleanName,
                "mobileNumber" to cleanMobile,
                "language" to language.name,
                "kdfSaltBase64" to kdfSaltBase64,
                "wrappedDekByMaster" to wrappedDekByMaster,
                "wrappedDekByRecovery" to wrappedDekByRecovery,
                "pinSaltBase64" to pinSaltBase64,
                "wrappedDekByPin" to wrappedDekByPin,
                "dpdpConsentAccepted" to true,
                "biometricEnabled" to biometricEnabled,
                "planTier" to PlanTier.FREE.name,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null }

            docRef.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateProfilePreferences(
        language: AppLanguage,
        biometricEnabled: Boolean,
        displayName: String,
        mobileNumber: String?
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("users").document(uid)
            docPath = docRef.path
            val cleanName = displayName.trim().take(80).ifEmpty { "Vault User" }
            val cleanMobile = mobileNumber?.trim()?.take(20)?.takeIf { it.length >= 7 }
            val updates = mutableMapOf<String, Any>(
                "displayName" to cleanName,
                "language" to language.name,
                "biometricEnabled" to biometricEnabled,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (cleanMobile != null) {
                updates["mobileNumber"] = cleanMobile
            } else {
                updates["mobileNumber"] = FieldValue.delete()
            }
            docRef.update(updates).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun updateWrappedKeys(
        kdfSaltBase64: String,
        wrappedDekByMaster: String,
        wrappedDekByRecovery: String,
        pinSaltBase64: String?,
        wrappedDekByPin: String?
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("users").document(uid)
            docPath = docRef.path
            val updates = mutableMapOf<String, Any>(
                "kdfSaltBase64" to kdfSaltBase64,
                "wrappedDekByMaster" to wrappedDekByMaster,
                "wrappedDekByRecovery" to wrappedDekByRecovery,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (pinSaltBase64 != null && wrappedDekByPin != null) {
                updates["pinSaltBase64"] = pinSaltBase64
                updates["wrappedDekByPin"] = wrappedDekByPin
            } else {
                updates["pinSaltBase64"] = FieldValue.delete()
                updates["wrappedDekByPin"] = FieldValue.delete()
            }
            docRef.update(updates).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun savePasswordEntry(
        entryId: String?,
        category: PasswordCategory,
        encryptedPayload: String,
        ivBase64: String
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/password_entries"
        return try {
            val uid = requireUserId()
            val colRef = db.collection("users").document(uid).collection("password_entries")
            val docRef = if (entryId.isNullOrBlank()) colRef.document() else colRef.document(entryId)
            docPath = docRef.path

            if (entryId.isNullOrBlank()) {
                val payload = mapOf(
                    "userId" to uid,
                    "category" to category.name,
                    "encryptedPayload" to encryptedPayload,
                    "ivBase64" to ivBase64,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.set(payload).await()
            } else {
                val updates = mapOf(
                    "category" to category.name,
                    "encryptedPayload" to encryptedPayload,
                    "ivBase64" to ivBase64,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                docRef.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, if (entryId.isNullOrBlank()) OperationType.CREATE else OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deletePasswordEntry(entryId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/password_entries/$entryId"
        return try {
            val uid = requireUserId()
            require(entryId.isNotBlank()) { "Entry ID must not be blank" }
            val docRef = db.collection("users").document(uid).collection("password_entries").document(entryId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun saveDocumentEntry(
        docId: String?,
        category: DocumentCategory,
        encryptedMetadata: String,
        metadataIvBase64: String,
        encryptedImageBase64: String,
        imageIvBase64: String,
        expiryEpochMillis: Long?
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/document_entries"
        return try {
            val uid = requireUserId()
            val colRef = db.collection("users").document(uid).collection("document_entries")
            val docRef = if (docId.isNullOrBlank()) colRef.document() else colRef.document(docId)
            docPath = docRef.path

            if (docId.isNullOrBlank()) {
                val payload = mapOf(
                    "userId" to uid,
                    "category" to category.name,
                    "encryptedMetadata" to encryptedMetadata,
                    "metadataIvBase64" to metadataIvBase64,
                    "encryptedImageBase64" to encryptedImageBase64,
                    "imageIvBase64" to imageIvBase64,
                    "expiryEpochMillis" to expiryEpochMillis,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null }
                docRef.set(payload).await()
            } else {
                val updates = mutableMapOf<String, Any>(
                    "category" to category.name,
                    "encryptedMetadata" to encryptedMetadata,
                    "metadataIvBase64" to metadataIvBase64,
                    "encryptedImageBase64" to encryptedImageBase64,
                    "imageIvBase64" to imageIvBase64,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (expiryEpochMillis != null && expiryEpochMillis > 0L) {
                    updates["expiryEpochMillis"] = expiryEpochMillis
                } else {
                    updates["expiryEpochMillis"] = FieldValue.delete()
                }
                docRef.update(updates).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, if (docId.isNullOrBlank()) OperationType.CREATE else OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteDocumentEntry(docId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/document_entries/$docId"
        return try {
            val uid = requireUserId()
            require(docId.isNotBlank()) { "Document ID must not be blank" }
            val docRef = db.collection("users").document(uid).collection("document_entries").document(docId)
            docPath = docRef.path
            docRef.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteAllUserData(): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}"
        return try {
            val uid = requireUserId()
            val userRef = db.collection("users").document(uid)
            docPath = userRef.path

            val passwords = userRef.collection("password_entries").get().await()
            val documents = userRef.collection("document_entries").get().await()

            val batch = db.batch()
            passwords.documents.forEach { batch.delete(it.reference) }
            documents.documents.forEach { batch.delete(it.reference) }
            batch.delete(userRef)
            batch.commit().await()

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }
}
