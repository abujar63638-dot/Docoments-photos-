package com.example.ui

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.crypto.DocumentMetadataPayload
import com.example.crypto.PasswordPayload
import com.example.crypto.VaultCrypto
import com.example.data.VaultLockPreferences
import com.example.data.VaultRepository
import com.example.model.AppLanguage
import com.example.model.DocumentCategory
import com.example.model.DocumentItem
import com.example.model.EncryptedDocumentEntry
import com.example.model.EncryptedPasswordEntry
import com.example.model.PasswordCategory
import com.example.model.PasswordItem
import com.example.model.PlanTier
import com.example.model.UserProfile
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.crypto.SecretKey

sealed interface VaultStage {
    data object Loading : VaultStage
    data object NeedsVaultSetup : VaultStage
    data class ShowRecoveryKey(val recoveryKey: String) : VaultStage
    data class Locked(val profile: UserProfile) : VaultStage
    data class Unlocked(val profile: UserProfile) : VaultStage
    data class Error(val message: String) : VaultStage
}

class VaultViewModel(
    private val repository: VaultRepository,
    private val lockPrefs: VaultLockPreferences,
    private val currentUserId: String,
    val initialDisplayName: String,
    private val onClearClipboard: () -> Unit
) : ViewModel() {

    private val _dek = MutableStateFlow<SecretKey?>(null)
    private val _pendingRecoveryKey = MutableStateFlow<String?>(null)
    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _unlockError = MutableStateFlow<String?>(null)
    val unlockError: StateFlow<String?> = _unlockError.asStateFlow()

    private val _failedAttempts = MutableStateFlow(0)
    val failedAttempts: StateFlow<Int> = _failedAttempts.asStateFlow()

    private val _lockoutRemainingSeconds = MutableStateFlow(0L)
    val lockoutRemainingSeconds: StateFlow<Long> = _lockoutRemainingSeconds.asStateFlow()

    private val _canUseBiometricUnlock = MutableStateFlow(false)
    val canUseBiometricUnlock: StateFlow<Boolean> = _canUseBiometricUnlock.asStateFlow()

    private val _clipboardSecondsRemaining = MutableStateFlow(0)
    val clipboardSecondsRemaining: StateFlow<Int> = _clipboardSecondsRemaining.asStateFlow()

    private val _showFreeLimitDialog = MutableStateFlow(false)
    val showFreeLimitDialog: StateFlow<Boolean> = _showFreeLimitDialog.asStateFlow()

    private val _language = MutableStateFlow(AppLanguage.HINGLISH)
    val language: StateFlow<AppLanguage> = _language.asStateFlow()

    private var lockoutJob: Job? = null
    private var clipboardJob: Job? = null
    private var backgroundedElapsedMs: Long? = null

    private sealed interface ProfileLoadState {
        data object Loading : ProfileLoadState
        data class Loaded(val profile: UserProfile?) : ProfileLoadState
        data class Error(val message: String) : ProfileLoadState
    }

    private val profileFlow: StateFlow<ProfileLoadState> = repository.observeProfile(currentUserId)
        .map<UserProfile?, ProfileLoadState> { profile ->
            if (profile != null) {
                _language.value = AppLanguage.fromRaw(profile.language)
            }
            ProfileLoadState.Loaded(profile)
        }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing profile", rootError)
            emit(ProfileLoadState.Error(rootError.message ?: "Failed to load vault profile"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = ProfileLoadState.Loading
        )

    val vaultStage: StateFlow<VaultStage> = combine(
        profileFlow,
        _dek,
        _pendingRecoveryKey
    ) { profileState, dek, pendingRecovery ->
        when (profileState) {
            is ProfileLoadState.Loading -> VaultStage.Loading
            is ProfileLoadState.Error -> VaultStage.Error(profileState.message)
            is ProfileLoadState.Loaded -> {
                val profile = profileState.profile
                when {
                    profile == null -> VaultStage.NeedsVaultSetup
                    pendingRecovery != null -> VaultStage.ShowRecoveryKey(pendingRecovery)
                    dek == null -> VaultStage.Locked(profile)
                    else -> VaultStage.Unlocked(profile)
                }
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000L),
        initialValue = VaultStage.Loading
    )

    val passwords: StateFlow<List<PasswordItem>> = combine(
        repository.observeEncryptedPasswords(currentUserId)
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                Log.w(TAG, "Error observing passwords", firestoreError ?: error)
                emit(emptyList())
            },
        _dek
    ) { encryptedList: List<EncryptedPasswordEntry>, dek: SecretKey? ->
        if (dek == null) {
            emptyList()
        } else {
            encryptedList.mapNotNull { entry ->
                try {
                    val payload = VaultCrypto.decryptPasswordPayload(
                        entry.encryptedPayload,
                        entry.ivBase64,
                        dek
                    )
                    PasswordItem(
                        id = entry.id,
                        category = PasswordCategory.fromRaw(entry.category),
                        title = payload.title,
                        username = payload.username,
                        password = payload.password,
                        note = payload.note,
                        createdAt = entry.createdAt,
                        updatedAt = entry.updatedAt
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to decrypt password entry ${entry.id}", e)
                    null
                }
            }.sortedByDescending { it.updatedAt ?: it.createdAt ?: Timestamp(0, 0) }
        }
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = emptyList()
        )

    val documents: StateFlow<List<DocumentItem>> = combine(
        repository.observeEncryptedDocuments(currentUserId)
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                Log.w(TAG, "Error observing documents", firestoreError ?: error)
                emit(emptyList())
            },
        _dek
    ) { encryptedList: List<EncryptedDocumentEntry>, dek: SecretKey? ->
        if (dek == null) {
            emptyList()
        } else {
            encryptedList.mapNotNull { entry ->
                try {
                    val meta = VaultCrypto.decryptDocumentMetadata(
                        entry.encryptedMetadata,
                        entry.metadataIvBase64,
                        dek
                    )
                    val imageBytes = VaultCrypto.decryptBytes(
                        entry.encryptedImageBase64,
                        entry.imageIvBase64,
                        dek
                    )
                    DocumentItem(
                        id = entry.id,
                        category = DocumentCategory.fromRaw(entry.category),
                        title = meta.title,
                        docNumber = meta.docNumber,
                        note = meta.note,
                        imageBytes = imageBytes,
                        expiryEpochMillis = entry.expiryEpochMillis,
                        createdAt = entry.createdAt,
                        updatedAt = entry.updatedAt
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to decrypt document entry ${entry.id}", e)
                    null
                }
            }.sortedByDescending { it.updatedAt ?: it.createdAt ?: Timestamp(0, 0) }
        }
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = emptyList()
        )

    init {
        viewModelScope.launch {
            lockPrefs.preferredLanguage.collect { prefLang ->
                if (profileFlow.value !is ProfileLoadState.Loaded || (profileFlow.value as ProfileLoadState.Loaded).profile == null) {
                    _language.value = prefLang
                }
            }
        }
        viewModelScope.launch {
            _failedAttempts.value = lockPrefs.getFailedAttempts(currentUserId)
            val lockoutUntil = lockPrefs.getLockoutUntilMillis(currentUserId)
            startLockoutCountdownIfNeeded(lockoutUntil)
            _canUseBiometricUnlock.value = lockPrefs.getSealedDekForBiometric(currentUserId) != null
        }
    }

    fun setLanguage(lang: AppLanguage) {
        _language.value = lang
        viewModelScope.launch {
            lockPrefs.setPreferredLanguage(lang)
            val currentProfile = (profileFlow.value as? ProfileLoadState.Loaded)?.profile
            if (currentProfile != null) {
                repository.updateProfilePreferences(
                    language = lang,
                    biometricEnabled = currentProfile.biometricEnabled,
                    displayName = currentProfile.displayName,
                    mobileNumber = currentProfile.mobileNumber
                )
            }
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    fun dismissFreeLimitDialog() {
        _showFreeLimitDialog.value = false
    }

    fun setupNewVault(
        displayName: String,
        mobileNumber: String?,
        masterPassword: String,
        quickPin: String?,
        biometricEnabled: Boolean
    ) {
        if (masterPassword.length < 8) {
            _unlockError.value = "Master password must be at least 8 characters."
            return
        }
        if (!quickPin.isNullOrBlank() && (quickPin.length !in 4..6 || !quickPin.all { it.isDigit() })) {
            _unlockError.value = "Quick PIN must be 4 to 6 digits."
            return
        }
        _isBusy.value = true
        _unlockError.value = null
        viewModelScope.launch {
            try {
                val (dek, recoveryKey, result) = withContext(Dispatchers.Default) {
                    val newDek = VaultCrypto.generateDek()
                    val masterSalt = VaultCrypto.generateSaltBase64()
                    val masterKek = VaultCrypto.deriveKek(masterPassword, masterSalt)
                    val wrappedByMaster = VaultCrypto.wrapDek(newDek, masterKek)

                    val recKey = VaultCrypto.generateRecoveryKey()
                    val recKek = VaultCrypto.deriveKek(VaultCrypto.normalizeRecoveryKey(recKey), masterSalt)
                    val wrappedByRecovery = VaultCrypto.wrapDek(newDek, recKek)

                    var pinSalt: String? = null
                    var wrappedByPin: String? = null
                    if (!quickPin.isNullOrBlank()) {
                        pinSalt = VaultCrypto.generateSaltBase64()
                        val pinKek = VaultCrypto.deriveKek(quickPin, pinSalt)
                        wrappedByPin = VaultCrypto.wrapDek(newDek, pinKek)
                    }

                    val saveRes = repository.createUserProfile(
                        displayName = displayName,
                        mobileNumber = mobileNumber,
                        language = _language.value,
                        kdfSaltBase64 = masterSalt,
                        wrappedDekByMaster = wrappedByMaster,
                        wrappedDekByRecovery = wrappedByRecovery,
                        pinSaltBase64 = pinSalt,
                        wrappedDekByPin = wrappedByPin,
                        biometricEnabled = biometricEnabled
                    )
                    Triple(newDek, recKey, saveRes)
                }

                result.onSuccess {
                    if (biometricEnabled) {
                        val sealed = VaultCrypto.sealDekWithKeystore(currentUserId, dek)
                        lockPrefs.saveSealedDekForBiometric(currentUserId, sealed)
                        _canUseBiometricUnlock.value = sealed != null
                    }
                    lockPrefs.clearLockout(currentUserId)
                    _dek.value = dek
                    _pendingRecoveryKey.value = recoveryKey
                }.onFailure { err ->
                    _unlockError.value = err.localizedMessage ?: "Could not save vault profile"
                }
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun acknowledgeRecoveryKeySaved() {
        _pendingRecoveryKey.value = null
    }

    fun unlockWithSecret(profile: UserProfile, secret: String, isPinMode: Boolean) {
        if (_lockoutRemainingSeconds.value > 0L) return
        if (secret.isBlank()) {
            _unlockError.value = if (isPinMode) "Enter your 4–6 digit PIN" else "Enter your Master Password"
            return
        }
        _isBusy.value = true
        _unlockError.value = null
        viewModelScope.launch {
            try {
                val unwrapped: SecretKey? = withContext(Dispatchers.Default) {
                    try {
                        if (isPinMode && !profile.pinSaltBase64.isNullOrBlank() && !profile.wrappedDekByPin.isNullOrBlank()) {
                            val kek = VaultCrypto.deriveKek(secret, profile.pinSaltBase64)
                            VaultCrypto.unwrapDek(profile.wrappedDekByPin, kek)
                        } else {
                            val kek = VaultCrypto.deriveKek(secret, profile.kdfSaltBase64)
                            VaultCrypto.unwrapDek(profile.wrappedDekByMaster, kek)
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
                if (unwrapped != null) {
                    lockPrefs.clearLockout(currentUserId)
                    _failedAttempts.value = 0
                    if (profile.biometricEnabled) {
                        val sealed = VaultCrypto.sealDekWithKeystore(currentUserId, unwrapped)
                        lockPrefs.saveSealedDekForBiometric(currentUserId, sealed)
                        _canUseBiometricUnlock.value = sealed != null
                    }
                    _dek.value = unwrapped
                } else {
                    val (attempts, lockoutUntil) = lockPrefs.recordFailedAttempt(currentUserId)
                    _failedAttempts.value = attempts
                    startLockoutCountdownIfNeeded(lockoutUntil)
                    _unlockError.value = if (lockoutUntil > System.currentTimeMillis()) {
                        "Too many wrong attempts. Locked for 15 minutes."
                    } else {
                        "Incorrect ${if (isPinMode) "PIN" else "Master Password"} (${5 - attempts} left)"
                    }
                }
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun unlockWithBiometric(profile: UserProfile) {
        if (_lockoutRemainingSeconds.value > 0L) return
        viewModelScope.launch {
            val sealed = lockPrefs.getSealedDekForBiometric(currentUserId)
            val restored = sealed?.let { VaultCrypto.unsealDekWithKeystore(currentUserId, it) }
            if (restored != null) {
                lockPrefs.clearLockout(currentUserId)
                _failedAttempts.value = 0
                _unlockError.value = null
                _dek.value = restored
            } else {
                _unlockError.value = "Biometric key unavailable. Please enter PIN or Master Password once."
                _canUseBiometricUnlock.value = false
            }
        }
    }

    fun recoverWithRecoveryKey(
        profile: UserProfile,
        recoveryKeyInput: String,
        newMasterPassword: String,
        newQuickPin: String?
    ) {
        if (newMasterPassword.length < 8) {
            _unlockError.value = "New Master Password must be at least 8 characters."
            return
        }
        if (!newQuickPin.isNullOrBlank() && (newQuickPin.length !in 4..6 || !newQuickPin.all { it.isDigit() })) {
            _unlockError.value = "Quick PIN must be 4 to 6 digits."
            return
        }
        _isBusy.value = true
        _unlockError.value = null
        viewModelScope.launch {
            try {
                val normalized = VaultCrypto.normalizeRecoveryKey(recoveryKeyInput)
                val recoveredDek = withContext(Dispatchers.Default) {
                    try {
                        val recKek = VaultCrypto.deriveKek(normalized, profile.kdfSaltBase64)
                        VaultCrypto.unwrapDek(profile.wrappedDekByRecovery, recKek)
                    } catch (_: Exception) {
                        null
                    }
                }
                if (recoveredDek == null) {
                    _unlockError.value = "Invalid Recovery Key. Please check all 24 characters."
                    return@launch
                }

                val (newSalt, wrappedMaster, newRecKey, wrappedRec, pinSalt, wrappedPin) =
                    withContext(Dispatchers.Default) {
                        val salt = VaultCrypto.generateSaltBase64()
                        val masterKek = VaultCrypto.deriveKek(newMasterPassword, salt)
                        val wMaster = VaultCrypto.wrapDek(recoveredDek, masterKek)

                        val nextRecKey = VaultCrypto.generateRecoveryKey()
                        val nextRecKek = VaultCrypto.deriveKek(VaultCrypto.normalizeRecoveryKey(nextRecKey), salt)
                        val wRec = VaultCrypto.wrapDek(recoveredDek, nextRecKek)

                        var pSalt: String? = null
                        var wPin: String? = null
                        if (!newQuickPin.isNullOrBlank()) {
                            pSalt = VaultCrypto.generateSaltBase64()
                            val pKek = VaultCrypto.deriveKek(newQuickPin, pSalt)
                            wPin = VaultCrypto.wrapDek(recoveredDek, pKek)
                        }
                        RecoveryRotationResult(salt, wMaster, nextRecKey, wRec, pSalt, wPin)
                    }

                val updateRes = repository.updateWrappedKeys(
                    kdfSaltBase64 = newSalt,
                    wrappedDekByMaster = wrappedMaster,
                    wrappedDekByRecovery = wrappedRec,
                    pinSaltBase64 = pinSalt,
                    wrappedDekByPin = wrappedPin
                )
                updateRes.onSuccess {
                    lockPrefs.clearLockout(currentUserId)
                    _failedAttempts.value = 0
                    if (profile.biometricEnabled) {
                        val sealed = VaultCrypto.sealDekWithKeystore(currentUserId, recoveredDek)
                        lockPrefs.saveSealedDekForBiometric(currentUserId, sealed)
                        _canUseBiometricUnlock.value = sealed != null
                    }
                    _dek.value = recoveredDek
                    _pendingRecoveryKey.value = newRecKey
                }.onFailure { err ->
                    _unlockError.value = err.localizedMessage ?: "Failed to reset vault key"
                }
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun rotateRecoveryKey(profile: UserProfile) {
        val dek = _dek.value ?: return
        _isBusy.value = true
        viewModelScope.launch {
            try {
                val (newRecKey, wrappedRec) = withContext(Dispatchers.Default) {
                    val key = VaultCrypto.generateRecoveryKey()
                    val recKek = VaultCrypto.deriveKek(
                        VaultCrypto.normalizeRecoveryKey(key),
                        profile.kdfSaltBase64
                    )
                    key to VaultCrypto.wrapDek(dek, recKek)
                }
                repository.updateWrappedKeys(
                    kdfSaltBase64 = profile.kdfSaltBase64,
                    wrappedDekByMaster = profile.wrappedDekByMaster,
                    wrappedDekByRecovery = wrappedRec,
                    pinSaltBase64 = profile.pinSaltBase64,
                    wrappedDekByPin = profile.wrappedDekByPin
                ).onSuccess {
                    _pendingRecoveryKey.value = newRecKey
                }.onFailure { err ->
                    _statusMessage.value = err.localizedMessage ?: "Failed to rotate recovery key"
                }
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun toggleBiometricSetting(profile: UserProfile, enabled: Boolean) {
        val dek = _dek.value ?: return
        viewModelScope.launch {
            if (enabled) {
                val sealed = VaultCrypto.sealDekWithKeystore(currentUserId, dek)
                lockPrefs.saveSealedDekForBiometric(currentUserId, sealed)
                _canUseBiometricUnlock.value = sealed != null
            } else {
                lockPrefs.saveSealedDekForBiometric(currentUserId, null)
                VaultCrypto.deleteKeystoreKey(currentUserId)
                _canUseBiometricUnlock.value = false
            }
            repository.updateProfilePreferences(
                language = AppLanguage.fromRaw(profile.language),
                biometricEnabled = enabled,
                displayName = profile.displayName,
                mobileNumber = profile.mobileNumber
            )
        }
    }

    fun savePassword(
        existingId: String?,
        category: PasswordCategory,
        title: String,
        username: String,
        password: String,
        note: String,
        planTier: PlanTier
    ) {
        val dek = _dek.value ?: return
        if (existingId == null && planTier == PlanTier.FREE && passwords.value.size >= FREE_PASSWORD_LIMIT) {
            _showFreeLimitDialog.value = true
            return
        }
        _isBusy.value = true
        viewModelScope.launch {
            try {
                val blob = withContext(Dispatchers.Default) {
                    VaultCrypto.encryptPasswordPayload(
                        PasswordPayload(
                            title = title.trim(),
                            username = username.trim(),
                            password = password,
                            note = note.trim()
                        ),
                        dek
                    )
                }
                repository.savePasswordEntry(
                    entryId = existingId,
                    category = category,
                    encryptedPayload = blob.ciphertextBase64,
                    ivBase64 = blob.ivBase64
                ).onFailure { err ->
                    _statusMessage.value = err.localizedMessage ?: "Could not save password"
                }
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun deletePassword(entryId: String) {
        viewModelScope.launch {
            repository.deletePasswordEntry(entryId).onFailure { err ->
                _statusMessage.value = err.localizedMessage ?: "Could not delete password"
            }
        }
    }

    fun saveDocument(
        existingId: String?,
        category: DocumentCategory,
        title: String,
        docNumber: String,
        note: String,
        imageBytes: ByteArray,
        expiryEpochMillis: Long?,
        planTier: PlanTier
    ) {
        val dek = _dek.value ?: return
        if (existingId == null && planTier == PlanTier.FREE && documents.value.size >= FREE_DOCUMENT_LIMIT) {
            _showFreeLimitDialog.value = true
            return
        }
        _isBusy.value = true
        viewModelScope.launch {
            try {
                val (metaBlob, imgBlob) = withContext(Dispatchers.Default) {
                    val mBlob = VaultCrypto.encryptDocumentMetadata(
                        DocumentMetadataPayload(
                            title = title.trim(),
                            docNumber = docNumber.trim(),
                            note = note.trim()
                        ),
                        dek
                    )
                    val iBlob = VaultCrypto.encryptBytes(imageBytes, dek)
                    mBlob to iBlob
                }
                if (imgBlob.ciphertextBase64.length > 740_000) {
                    _statusMessage.value = "Photo is too large even after compression. Please pick a smaller photo."
                    return@launch
                }
                repository.saveDocumentEntry(
                    docId = existingId,
                    category = category,
                    encryptedMetadata = metaBlob.ciphertextBase64,
                    metadataIvBase64 = metaBlob.ivBase64,
                    encryptedImageBase64 = imgBlob.ciphertextBase64,
                    imageIvBase64 = imgBlob.ivBase64,
                    expiryEpochMillis = expiryEpochMillis
                ).onFailure { err ->
                    _statusMessage.value = err.localizedMessage ?: "Could not save document"
                }
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun deleteDocument(docId: String) {
        viewModelScope.launch {
            repository.deleteDocumentEntry(docId).onFailure { err ->
                _statusMessage.value = err.localizedMessage ?: "Could not delete document"
            }
        }
    }

    fun startClipboardClearTimer() {
        clipboardJob?.cancel()
        clipboardJob = viewModelScope.launch {
            for (sec in 30 downTo 1) {
                _clipboardSecondsRemaining.value = sec
                delay(1000L)
            }
            _clipboardSecondsRemaining.value = 0
            onClearClipboard()
        }
    }

    fun lockVault() {
        _dek.value = null
        _unlockError.value = null
    }

    fun onAppBackgrounded() {
        if (_dek.value != null) {
            backgroundedElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    fun onAppForegrounded() {
        val bgAt = backgroundedElapsedMs ?: return
        backgroundedElapsedMs = null
        if (SystemClock.elapsedRealtime() - bgAt >= AUTO_LOCK_BACKGROUND_MS) {
            lockVault()
        }
    }

    fun deleteAllDataAndSignOut(onErased: () -> Unit) {
        _isBusy.value = true
        viewModelScope.launch {
            try {
                repository.deleteAllUserData()
                    .onSuccess {
                        lockPrefs.clearUserLocalState(currentUserId)
                        VaultCrypto.deleteKeystoreKey(currentUserId)
                        _dek.value = null
                        onErased()
                    }
                    .onFailure { err ->
                        _statusMessage.value = err.localizedMessage ?: "Could not delete data"
                    }
            } finally {
                _isBusy.value = false
            }
        }
    }

    private fun startLockoutCountdownIfNeeded(lockoutUntilMillis: Long) {
        lockoutJob?.cancel()
        val remainingMs = lockoutUntilMillis - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            _lockoutRemainingSeconds.value = 0L
            return
        }
        lockoutJob = viewModelScope.launch {
            while (true) {
                val left = (lockoutUntilMillis - System.currentTimeMillis()) / 1000L
                if (left <= 0L) {
                    _lockoutRemainingSeconds.value = 0L
                    break
                }
                _lockoutRemainingSeconds.value = left
                delay(1000L)
            }
        }
    }

    private data class RecoveryRotationResult(
        val salt: String,
        val wrappedMaster: String,
        val recoveryKey: String,
        val wrappedRecovery: String,
        val pinSalt: String?,
        val wrappedPin: String?
    )

    companion object {
        private const val TAG = "VaultViewModel"
        const val FREE_PASSWORD_LIMIT = 10
        const val FREE_DOCUMENT_LIMIT = 5
        private const val AUTO_LOCK_BACKGROUND_MS = 60_000L
    }
}
