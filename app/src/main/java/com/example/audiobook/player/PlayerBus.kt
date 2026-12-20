package com.example.audiobook.player

import kotlinx.coroutines.flow.MutableStateFlow

data class PlayerState(
    val bookId: String? = null,
    val title: String = "",
    val author: String = "",
    val chapterTitles: List<String> = emptyList(),
    val chapter: Int = 0,
    val paragraph: Int = 0,
    val paragraphCount: Int = 0,
    val currentText: String = "",
    val playing: Boolean = false,
    val speed: Float = 1f,
    val error: String? = null,
)

/** Сервис пишет сюда состояние, UI его читает. */
object PlayerBus {
    val state = MutableStateFlow(PlayerState())
}
