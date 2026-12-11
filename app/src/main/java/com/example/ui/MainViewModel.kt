package com.example.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.ai.GeminiTextFixer
import com.example.ai.KeyVerificationResult
import com.example.ai.MissingApiKeyException
import com.example.ai.StreamEvent
import com.example.data.FixPreferencesRepository
import com.example.data.SecureApiKeyStore
import com.example.model.FixHistoryItem
import com.example.model.FixMode
import com.example.model.FixSettings
import com.example.model.GeminiModelInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val TAG = "MainViewModel"

sealed interface KeyVerificationUiState {
    data object Idle : KeyVerificationUiState
    data object Checking : KeyVerificationUiState
    data class Valid(val message: String) : KeyVerificationUiState
    data class Invalid(val message: String) : KeyVerificationUiState
}

data class PendingFixConfirmation(
    val originalText: String,
    val correctedText: String,
    val mode: FixMode
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = FixPreferencesRepository(application)
    private val keyStore = SecureApiKeyStore(application)
    private val fixer = GeminiTextFixer()

    val hasApiKey: StateFlow<Boolean> = keyStore.hasKeyFlow

    private val _maskedApiKey = MutableStateFlow(keyStore.getMaskedApiKey())
    val maskedApiKey: StateFlow<String?> = _maskedApiKey.asStateFlow()

    private val _keyVerificationState = MutableStateFlow<KeyVerificationUiState>(KeyVerificationUiState.Idle)
    val keyVerificationState: StateFlow<KeyVerificationUiState> = _keyVerificationState.asStateFlow()

    private val _isLoadingModels = MutableStateFlow(false)
    val isLoadingModels: StateFlow<Boolean> = _isLoadingModels.asStateFlow()

    val settings: StateFlow<FixSettings> = repository.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = FixSettings()
    )

    val availableModels: StateFlow<List<GeminiModelInfo>> = repository.availableModelsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val history: StateFlow<List<FixHistoryItem>> = repository.historyFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    private val _playgroundUiState = MutableStateFlow<FixUiState>(FixUiState.Idle)
    val playgroundUiState: StateFlow<FixUiState> = _playgroundUiState.asStateFlow()

    private val _undoOriginalText = MutableStateFlow<String?>(null)
    val undoOriginalText: StateFlow<String?> = _undoOriginalText.asStateFlow()

    private val _pendingPlaygroundConfirmation = MutableStateFlow<PendingFixConfirmation?>(null)
    val pendingPlaygroundConfirmation: StateFlow<PendingFixConfirmation?> =
        _pendingPlaygroundConfirmation.asStateFlow()

    private var activeJob: Job? = null

    init {
        viewModelScope.launch {
            val savedKey = keyStore.getApiKey()
            val cachedModels = repository.availableModelsFlow.first()
            if (!savedKey.isNullOrBlank() && cachedModels.isEmpty()) {
                refreshAvailableModels(silent = true)
            }
        }
    }

    fun saveApiKey(rawKey: String): Boolean {
        val cleaned = rawKey.trim()
        if (cleaned.isEmpty()) {
            _keyVerificationState.value = KeyVerificationUiState.Invalid(
                getApplication<Application>().getString(R.string.api_key_verify_empty)
            )
            return false
        }
        keyStore.saveApiKey(cleaned)
        _maskedApiKey.value = keyStore.getMaskedApiKey()
        _keyVerificationState.value = KeyVerificationUiState.Idle
        refreshAvailableModels(silent = true)
        return true
    }

    fun verifyKey(rawInputKey: String, onVerifiedAndSaved: (() -> Unit)? = null) {
        val candidate = rawInputKey.trim().ifEmpty { keyStore.getApiKey().orEmpty() }
        if (candidate.isEmpty()) {
            _keyVerificationState.value = KeyVerificationUiState.Invalid(
                getApplication<Application>().getString(R.string.api_key_verify_empty)
            )
            return
        }

        viewModelScope.launch {
            _keyVerificationState.value = KeyVerificationUiState.Checking
            _isLoadingModels.value = true
            try {
                when (val result = fixer.verifyAndFetchModels(candidate)) {
                    is KeyVerificationResult.Valid -> {
                        keyStore.saveApiKey(candidate)
                        _maskedApiKey.value = keyStore.getMaskedApiKey()
                        repository.saveAvailableModels(result.models)
                        _keyVerificationState.value = KeyVerificationUiState.Valid(
                            getApplication<Application>().getString(
                                R.string.api_key_verify_success,
                                result.models.size
                            )
                        )
                        onVerifiedAndSaved?.invoke()
                    }
                    is KeyVerificationResult.Invalid -> {
                        _keyVerificationState.value = KeyVerificationUiState.Invalid(result.message)
                    }
                }
            } finally {
                _isLoadingModels.value = false
            }
        }
    }

    fun refreshAvailableModels(silent: Boolean = false) {
        val apiKey = keyStore.getApiKey()
        if (apiKey.isNullOrBlank()) return

        viewModelScope.launch {
            _isLoadingModels.value = true
            try {
                when (val result = fixer.verifyAndFetchModels(apiKey)) {
                    is KeyVerificationResult.Valid -> {
                        repository.saveAvailableModels(result.models)
                        if (!silent) {
                            _keyVerificationState.value = KeyVerificationUiState.Valid(
                                getApplication<Application>().getString(
                                    R.string.api_key_verify_success,
                                    result.models.size
                                )
                            )
                        }
                    }
                    is KeyVerificationResult.Invalid -> {
                        if (!silent) {
                            _keyVerificationState.value = KeyVerificationUiState.Invalid(result.message)
                        }
                    }
                }
            } finally {
                _isLoadingModels.value = false
            }
        }
    }

    fun deleteApiKey() {
        keyStore.deleteApiKey()
        _maskedApiKey.value = null
        _keyVerificationState.value = KeyVerificationUiState.Idle
        _playgroundUiState.value = FixUiState.Idle
        viewModelScope.launch {
            repository.clearAvailableModels()
        }
    }

    fun clearVerificationStatus() {
        if (_keyVerificationState.value !is KeyVerificationUiState.Checking) {
            _keyVerificationState.value = KeyVerificationUiState.Idle
        }
    }

    fun fixTextInPlayground(
        text: String,
        onCompletedReplace: (String) -> Unit
    ) {
        val apiKey = keyStore.getApiKey()
        if (apiKey.isNullOrBlank()) {
            _playgroundUiState.value = FixUiState.Error(
                getApplication<Application>().getString(R.string.overlay_missing_key_error)
            )
            return
        }

        if (text.isBlank()) {
            _playgroundUiState.value = FixUiState.Error(
                getApplication<Application>().getString(R.string.empty_text_warning)
            )
            return
        }

        val currentSettings = settings.value
        val discovered = availableModels.value
        activeJob?.cancel()
        activeJob = viewModelScope.launch {
            _playgroundUiState.value = FixUiState.Loading
            try {
                fixer.fixTextStream(text, apiKey, currentSettings, discovered).collect { event ->
                    when (event) {
                        is StreamEvent.Partial -> {
                            _playgroundUiState.value = FixUiState.Streaming(event.accumulatedText)
                        }
                        is StreamEvent.Completed -> {
                            if (currentSettings.confirmBeforeReplace) {
                                _playgroundUiState.value = FixUiState.Idle
                                _pendingPlaygroundConfirmation.value = PendingFixConfirmation(
                                    originalText = text,
                                    correctedText = event.finalText,
                                    mode = currentSettings.mode
                                )
                            } else {
                                _undoOriginalText.value = text
                                repository.addHistoryItem(
                                    original = text,
                                    corrected = event.finalText,
                                    mode = currentSettings.mode
                                )
                                _playgroundUiState.value = FixUiState.Success(event.finalText)
                                onCompletedReplace(event.finalText)
                            }
                        }
                    }
                }
            } catch (_: MissingApiKeyException) {
                _playgroundUiState.value = FixUiState.Error(
                    getApplication<Application>().getString(R.string.overlay_missing_key_error)
                )
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Playground fix timed out", e)
                _playgroundUiState.value = FixUiState.Error(
                    getApplication<Application>().getString(R.string.overlay_timeout_error)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Playground fix failed", e)
                _playgroundUiState.value = FixUiState.Error(
                    e.localizedMessage
                        ?: getApplication<Application>().getString(R.string.overlay_generic_error)
                )
            }
        }
    }

    fun consumeUndo(): String? {
        val original = _undoOriginalText.value
        _undoOriginalText.value = null
        _playgroundUiState.value = FixUiState.Idle
        return original
    }

    fun dismissPlaygroundStatus() {
        _playgroundUiState.value = FixUiState.Idle
    }

    fun confirmPlaygroundFix(onCompletedReplace: (String) -> Unit) {
        val pending = _pendingPlaygroundConfirmation.value ?: return
        _pendingPlaygroundConfirmation.value = null
        _undoOriginalText.value = pending.originalText
        _playgroundUiState.value = FixUiState.Success(pending.correctedText)
        onCompletedReplace(pending.correctedText)
        viewModelScope.launch {
            repository.addHistoryItem(
                original = pending.originalText,
                corrected = pending.correctedText,
                mode = pending.mode
            )
        }
    }

    fun dismissPlaygroundConfirmation() {
        _pendingPlaygroundConfirmation.value = null
    }

    fun setMode(mode: FixMode) {
        viewModelScope.launch { repository.setMode(mode) }
    }

    fun setSelectedModelId(modelId: String) {
        viewModelScope.launch { repository.setSelectedModelId(modelId) }
    }

    fun setConfirmBeforeReplace(enabled: Boolean) {
        viewModelScope.launch { repository.setConfirmBeforeReplace(enabled) }
    }

    fun setPreserveLanguage(enabled: Boolean) {
        viewModelScope.launch { repository.setPreserveLanguage(enabled) }
    }

    fun setCustomRule(rule: String) {
        viewModelScope.launch { repository.setCustomRule(rule) }
    }

    fun clearHistory() {
        viewModelScope.launch { repository.clearHistory() }
    }
}
