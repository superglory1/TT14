package com.tsc.flashcard.data

import android.content.Context
import com.tsc.flashcard.util.XlsxHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class CardRepository(private val context: Context) {

    private val storageFile: File
        get() = File(context.filesDir, "tsc_cards.json")

    val imageDir: File
        get() = File(context.filesDir, "card_images").apply { if (!exists()) mkdirs() }

    fun getImageFile(name: String): File = File(imageDir, name)

    fun loadCards(): MutableList<FlashCard> {
        if (storageFile.exists()) {
            try {
                val jsonText = storageFile.readText(Charsets.UTF_8)
                val arr = JSONArray(jsonText)
                val list = mutableListOf<FlashCard>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val sel = obj.optString("selectedAnswer", "A").uppercase()
                    list.add(
                        FlashCard(
                            id = obj.optString("id"),
                            part = obj.optInt("part", 3),
                            no = obj.optInt("no", i + 1),
                            question = obj.optString("question"),
                            answer = obj.optString("answer"),
                            level = obj.optInt("level", 1).coerceIn(1, 4),
                            answerB = obj.optString("answerB", ""),
                            selectedAnswer = if (sel == "B") "B" else "A",
                            imageFile = obj.optString("imageFile", "")
                        )
                    )
                }
                if (list.isNotEmpty()) return list
            } catch (_: Exception) {
                // Fallback to bundled default_tsc.xlsx
            }
        }
        return loadBundledDefault().also { saveCards(it) }
    }

    fun loadBundledDefault(): MutableList<FlashCard> {
        return try {
            context.assets.open("default_tsc.xlsx").use { input ->
                XlsxHelper.readCards(input, imageDir).map { it.copy(level = 1) }.toMutableList()
            }
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveCards(cards: List<FlashCard>) {
        val arr = JSONArray()
        for (c in cards) {
            val obj = JSONObject()
            obj.put("id", c.id)
            obj.put("part", c.part)
            obj.put("no", c.no)
            obj.put("question", c.question)
            obj.put("answer", c.answer)
            obj.put("level", c.level.coerceIn(1, 4))
            obj.put("answerB", c.answerB)
            obj.put("selectedAnswer", if (c.selectedAnswer == "B") "B" else "A")
            obj.put("imageFile", c.imageFile)
            arr.put(obj)
        }
        storageFile.writeText(arr.toString(), Charsets.UTF_8)
    }
}
