package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.AppLanguage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.vaultDataStore: DataStore<Preferences> by preferencesDataStore(name = "vault_lock_prefs")

class VaultLockPreferences(private val context: Context) {

    private fun failedAttemptsKey(uid: String) = intPreferencesKey("failed_attempts_$uid")
    private fun lockoutUntilKey(uid: String) = longPreferencesKey("lockout_until_$uid")
    private fun sealedDekKey(uid: String) = stringPreferencesKey("sealed_dek_$uid")
    private val languageKey = stringPreferencesKey("app_language")

    val preferredLanguage: Flow<AppLanguage> = context.vaultDataStore.data.map { prefs ->
        AppLanguage.fromRaw(prefs[languageKey])
    }

    suspend fun setPreferredLanguage(language: AppLanguage) {
        context.vaultDataStore.edit { prefs ->
            prefs[languageKey] = language.name
        }
    }

    suspend fun getFailedAttempts(uid: String): Int {
        return context.vaultDataStore.data.first()[failedAttemptsKey(uid)] ?: 0
    }

    suspend fun getLockoutUntilMillis(uid: String): Long {
        return context.vaultDataStore.data.first()[lockoutUntilKey(uid)] ?: 0L
    }

    suspend fun recordFailedAttempt(uid: String, maxAttempts: Int = 5, lockoutDurationMs: Long = 15 * 60 * 1000L): Pair<Int, Long> {
        var newCount = 0
        var lockoutUntil = 0L
        context.vaultDataStore.edit { prefs ->
            val current = prefs[failedAttemptsKey(uid)] ?: 0
            newCount = current + 1
            if (newCount >= maxAttempts) {
                lockoutUntil = System.currentTimeMillis() + lockoutDurationMs
                prefs[lockoutUntilKey(uid)] = lockoutUntil
                prefs[failedAttemptsKey(uid)] = 0
                newCount = maxAttempts
            } else {
                prefs[failedAttemptsKey(uid)] = newCount
                lockoutUntil = prefs[lockoutUntilKey(uid)] ?: 0L
            }
        }
        return newCount to lockoutUntil
    }

    suspend fun clearLockout(uid: String) {
        context.vaultDataStore.edit { prefs ->
            prefs.remove(failedAttemptsKey(uid))
            prefs.remove(lockoutUntilKey(uid))
        }
    }

    suspend fun saveSealedDekForBiometric(uid: String, sealed: String?) {
        context.vaultDataStore.edit { prefs ->
            if (sealed == null) {
                prefs.remove(sealedDekKey(uid))
            } else {
                prefs[sealedDekKey(uid)] = sealed
            }
        }
    }

    suspend fun getSealedDekForBiometric(uid: String): String? {
        return context.vaultDataStore.data.first()[sealedDekKey(uid)]
    }

    suspend fun clearUserLocalState(uid: String) {
        context.vaultDataStore.edit { prefs ->
            prefs.remove(failedAttemptsKey(uid))
            prefs.remove(lockoutUntilKey(uid))
            prefs.remove(sealedDekKey(uid))
        }
    }
}
