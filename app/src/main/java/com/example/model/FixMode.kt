package com.example.model

import androidx.annotation.StringRes
import com.example.R

enum class FixMode(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val descRes: Int,
    val promptInstruction: String
) {
    GRAMMAR(
        id = "grammar",
        titleRes = R.string.mode_grammar_title,
        descRes = R.string.mode_grammar_desc,
        promptInstruction = "Исправь все орфографические, грамматические, пунктуационные ошибки и опечатки. Бережно сохрани исходный смысл, структуру и естественный тон автора, не переписывая фразы без необходимости."
    ),
    FORMAL(
        id = "formal",
        titleRes = R.string.mode_formal_title,
        descRes = R.string.mode_formal_desc,
        promptInstruction = "Исправь ошибки и приведи текст к грамотному, вежливому официально-деловому стилю. Убери разговорный сленг и лишнюю фамильярность, сохранив точность смысла."
    ),
    CONCISE(
        id = "concise",
        titleRes = R.string.mode_concise_title,
        descRes = R.string.mode_concise_desc,
        promptInstruction = "Исправь все ошибки и сократи текст: убери слова-паразиты, повторы и воду, сделай формулировки максимально ясными, ёмкими и грамотными без потери ключевых деталей."
    ),
    FRIENDLY(
        id = "friendly",
        titleRes = R.string.mode_friendly_title,
        descRes = R.string.mode_friendly_desc,
        promptInstruction = "Исправь все ошибки и сделай текст живым, грамотным, тёплым и дружелюбным — подходящим для лёгкой переписки в мессенджере."
    );

    companion object {
        fun fromId(id: String?): FixMode =
            entries.firstOrNull { it.id == id } ?: GRAMMAR
    }
}

data class GeminiModelInfo(
    val id: String,
    val displayName: String,
    val description: String = ""
)

data class FixSettings(
    val mode: FixMode = FixMode.GRAMMAR,
    val selectedModelId: String = "",
    val confirmBeforeReplace: Boolean = false,
    val preserveLanguage: Boolean = true,
    val customRule: String = ""
)

data class FixHistoryItem(
    val id: String,
    val original: String,
    val corrected: String,
    val mode: FixMode,
    val timestampMillis: Long
)
