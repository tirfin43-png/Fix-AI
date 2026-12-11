package com.example.ui

sealed interface FixUiState {
    data object Idle : FixUiState
    data object Loading : FixUiState
    data class Streaming(val text: String) : FixUiState
    data class Success(val text: String) : FixUiState
    data class Error(val message: String) : FixUiState
}
