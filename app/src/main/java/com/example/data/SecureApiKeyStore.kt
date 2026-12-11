package com.example.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "SecureApiKeyStore"
private const val PREFS_FILE_NAME = "fix_ai_secure_keys"
private const val KEY_GEMINI_API_KEY = "gemini_api_key"

class SecureApiKeyStore(context: Context) {

    private val appContext = context.applicationContext

    private val encryptedPrefs: SharedPreferences by lazy {
        val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            PREFS_FILE_NAME,
            masterKeyAlias,
            appContext,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val _hasKeyFlow = MutableStateFlow(readSavedKey().isNullOrBlank().not())
    val hasKeyFlow: StateFlow<Boolean> = _hasKeyFlow.asStateFlow()

    fun getApiKey(): String? = readSavedKey()?.takeIf { it.isNotBlank() }

    fun getMaskedApiKey(): String? {
        val key = getApiKey() ?: return null
        return if (key.length > 8) {
            "${key.take(4)}••••${key.takeLast(4)}"
        } else {
            "••••"
        }
    }

    fun saveApiKey(rawKey: String) {
        val cleaned = rawKey.trim()
        if (cleaned.isEmpty()) {
            deleteApiKey()
            return
        }
        try {
            encryptedPrefs.edit()
                .putString(KEY_GEMINI_API_KEY, cleaned)
                .commit()
            _hasKeyFlow.value = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save API key to EncryptedSharedPreferences", e)
            throw e
        }
    }

    fun deleteApiKey() {
        try {
            encryptedPrefs.edit()
                .remove(KEY_GEMINI_API_KEY)
                .commit()
            _hasKeyFlow.value = false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete API key from EncryptedSharedPreferences", e)
            throw e
        }
    }

    private fun readSavedKey(): String? = try {
        encryptedPrefs.getString(KEY_GEMINI_API_KEY, null)
    } catch (e: Exception) {
        Log.e(TAG, "Failed to read API key from EncryptedSharedPreferences", e)
        null
    }
}
