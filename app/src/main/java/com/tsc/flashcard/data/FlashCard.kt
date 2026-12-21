package com.tsc.flashcard.data

import java.util.UUID

data class FlashCard(
    val id: String = UUID.randomUUID().toString(),
    var part: Int,
    var no: Int,
    var question: String,
    var answer: String,
    var level: Int = 1, // 1..4 (L1..L4), defaults to L1
    var answerB: String = "",
    var selectedAnswer: String = "A", // "A" or "B" per question
    var imageFile: String = "" // Local image filename for Part 7 picture questions
) {
    fun levelLabel(): String = "L${level.coerceIn(1, 4)}"

    fun hasAnswerB(): Boolean = answerB.isNotBlank()

    fun hasImage(): Boolean = imageFile.isNotBlank()

    fun activeAnswer(): String {
        return if (selectedAnswer == "B" && answerB.isNotBlank()) answerB else answer
    }
}
