package com.tsc.flashcard

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.tsc.flashcard.data.CardRepository
import com.tsc.flashcard.data.FlashCard
import com.tsc.flashcard.databinding.ActivityMainBinding
import com.tsc.flashcard.util.NaturalTtsManager
import com.tsc.flashcard.util.XlsxHelper
import java.util.Locale
import kotlin.math.ceil

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: CardRepository
    private lateinit var ttsManager: NaturalTtsManager

    private var allCards = mutableListOf<FlashCard>()
    private var filteredCards = mutableListOf<FlashCard>()
    private var currentIndex = 0
    private var isAnswerVisible = false
    private var isQuestionMinimized = false

    // Per-question countdown timer state
    private var partTimer: CountDownTimer? = null
    private var timerRemainingMs: Long = 0L
    private var timerRunning: Boolean = false
    private var timerFinished: Boolean = false

    companion object {
        private const val MENU_ID_GEMINI_SEARCH = 1001
        private const val MENU_ID_DECK_SEARCH = 1002
        private const val MENU_ID_TTS_SELECTION = 1003

        private const val DEFAULT_TIMER_P3 = 15
        private const val DEFAULT_TIMER_P4 = 25
        private const val DEFAULT_TIMER_P5 = 50
        private const val DEFAULT_TIMER_P6 = 40
        private const val DEFAULT_TIMER_P7 = 90
    }

    // Persistent filter & shuffle state
    private val selectedParts = mutableSetOf<Int>()
    private val selectedLevels = mutableSetOf<Int>()
    private var shuffleEnabled = false
    private var shuffledOrder = mutableListOf<String>()

    // Highlighted search term for current card
    private var highlightedWord: String = ""

    // Preferences
    private val prefs by lazy { getSharedPreferences("tsc_prefs", Context.MODE_PRIVATE) }
    private var fontSizeSp = 19f
    private var lineSpacingMult = 1.3f
    private var fontFamilyIdx = 0 // 0=Sans, 1=Serif, 2=Mono
    private var fontBold = false
    private var pendingImportReplace = true

    private val importXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) importExcelFromUri(uri, replace = pendingImportReplace)
    }

    private val exportXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri: Uri? ->
        if (uri != null) exportExcelToUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = CardRepository(this)
        ttsManager = NaturalTtsManager(this) { msg ->
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        loadSettings()
        allCards = repository.loadCards()
        applyPaneWeightsFromPrefs()
        setupDragDividers()
        setupListeners()
        applyFontSettings()

        val savedCardId = prefs.getString("last_card_id", null)
        applyFilters(resetIndex = true, preferredCardId = savedCardId)
    }

    override fun onPause() {
        super.onPause()
        if (timerRunning) {
            partTimer?.cancel()
            partTimer = null
            timerRunning = false
            updateTimerUi()
        }
    }

    override fun onDestroy() {
        partTimer?.cancel()
        partTimer = null
        ttsManager.shutdown()
        super.onDestroy()
    }

    private fun loadSettings() {
        fontSizeSp = prefs.getFloat("font_size", 19f)
        lineSpacingMult = prefs.getFloat("line_spacing", 1.3f)
        fontFamilyIdx = prefs.getInt("font_family", 0)
        fontBold = prefs.getBoolean("font_bold", false)
        isQuestionMinimized = prefs.getBoolean("question_minimized", false)

        // Restore saved filters & shuffle order
        selectedParts.clear()
        prefs.getString("filter_parts", "")
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.let { selectedParts.addAll(it) }

        selectedLevels.clear()
        prefs.getString("filter_levels", "")
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.let { selectedLevels.addAll(it) }

        shuffleEnabled = prefs.getBoolean("filter_shuffle", false)

        shuffledOrder.clear()
        val shuffleAlgoVer = prefs.getInt("shuffle_algo_version", 1)
        if (shuffleAlgoVer >= 2) {
            prefs.getString("shuffled_order", "")
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.let { shuffledOrder.addAll(it) }
        }
    }

    private fun saveFilterSettings() {
        prefs.edit()
            .putString("filter_parts", selectedParts.sorted().joinToString(","))
            .putString("filter_levels", selectedLevels.sorted().joinToString(","))
            .putBoolean("filter_shuffle", shuffleEnabled)
            .putInt("shuffle_algo_version", 2)
            .putString("shuffled_order", shuffledOrder.joinToString(","))
            .apply()
    }

    private fun saveLastCardId() {
        val id = currentCard()?.id ?: ""
        prefs.edit().putString("last_card_id", id).apply()
    }

    /**
     * Builds a Part-proportional interleaved random order:
     * - Each Part's questions are shuffled randomly within that Part.
     * - Parts are smoothly interleaved according to their exact share of the deck
     *   using staggered even-spacing positions ((i + offset_p) / count_p), followed by
     *   an adjacent-duplicate avoidance pass so no Part clumps back-to-back.
     * - Active filtered cards are interleaved first for exact ratio fidelity on the
     *   current filter, followed by remaining cards interleaved proportionally.
     */
    private fun interleaveProportionally(cards: List<FlashCard>): MutableList<FlashCard> {
        if (cards.size <= 1) return cards.toMutableList()
        val groups = cards.groupBy { it.part }
        val parts = groups.keys.shuffled()
        val numParts = parts.size
        if (numParts <= 1) return cards.shuffled().toMutableList()

        data class PositionedCard(val pos: Double, val card: FlashCard)
        val positioned = ArrayList<PositionedCard>(cards.size)

        for ((rank, part) in parts.withIndex()) {
            val partCards = groups[part]?.shuffled() ?: continue
            val count = partCards.size
            val offset = (rank + 0.5) / numParts.toDouble()
            for (i in 0 until count) {
                val pos = (i + offset) / count.toDouble()
                positioned.add(PositionedCard(pos, partCards[i]))
            }
        }
        positioned.sortBy { it.pos }

        val result = positioned.map { it.card }.toMutableList()
        // Soft anti-clump pass: avoid adjacent same-Part cards when a nearby neighbor differs
        for (i in 1 until result.size - 1) {
            if (result[i].part == result[i - 1].part && result[i + 1].part != result[i].part) {
                val tmp = result[i]
                result[i] = result[i + 1]
                result[i + 1] = tmp
            }
        }
        return result
    }

    private fun buildProportionalShuffledOrder(): MutableList<String> {
        val activeCards = allCards.filter { card ->
            val partOk = selectedParts.isEmpty() || selectedParts.contains(card.part)
            val levelOk = selectedLevels.isEmpty() || selectedLevels.contains(card.level)
            partOk && levelOk
        }
        val activeIds = activeCards.map { it.id }.toHashSet()
        val remainingCards = allCards.filter { !activeIds.contains(it.id) }

        val ordered = mutableListOf<String>()
        ordered.addAll(interleaveProportionally(activeCards).map { it.id })
        if (remainingCards.isNotEmpty()) {
            ordered.addAll(interleaveProportionally(remainingCards).map { it.id })
        }
        return ordered
    }

    private fun performReshuffle(showToast: Boolean = true) {
        shuffledOrder = buildProportionalShuffledOrder()
        shuffleEnabled = true
        saveFilterSettings()
        applyFilters(resetIndex = true)
        if (showToast) {
            Toast.makeText(this, "Part 비율에 맞춰 문제 순서를 균등하게 섞었습니다!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupListeners() {
        // Level Up / Down
        binding.btnLevelUp.setOnClickListener { changeCurrentLevel(+1) }
        binding.btnLevelDown.setOnClickListener { changeCurrentLevel(-1) }
        binding.tvLevelBadge.setOnClickListener { showQuickLevelDialog() }

        // Top controls
        binding.btnSearch.setOnClickListener {
            showSearchDialog("")
        }
        binding.btnFilter.setOnClickListener { showFilterDialog() }
        binding.btnFont.setOnClickListener { showFontDialog() }
        binding.btnMenu.setOnClickListener { showMainMenuDialog() }

        // Timer buttons (Pane 2 for Part 3~6, Pane 3 bar for Part 7)
        val timerClick = View.OnClickListener { onTimerButtonClicked() }
        val timerLongClick = View.OnLongClickListener {
            resetTimerForCurrentCard()
            Toast.makeText(this, "타이머가 초기화되었습니다.", Toast.LENGTH_SHORT).show()
            true
        }
        binding.btnTimer.setOnClickListener(timerClick)
        binding.btnTimer.setOnLongClickListener(timerLongClick)
        binding.btnTimerPart7.setOnClickListener(timerClick)
        binding.btnTimerPart7.setOnLongClickListener(timerLongClick)

        // Answer tap-to-reveal & range selection toggle (Pane 3)
        binding.answerMask.setOnClickListener { revealAnswer() }
        binding.part7ImageContainer.setOnClickListener { revealAnswer() }
        binding.ivPart7Question.setOnClickListener { revealAnswer() }
        binding.tvPart7BackToImage.setOnClickListener { hideAnswer() }
        binding.btnToggleAnswer.setOnClickListener {
            if (isAnswerVisible) hideAnswer() else revealAnswer()
        }
        binding.btnAnswerA.setOnClickListener { selectAnswerVariant("A") }
        binding.btnAnswerB.setOnClickListener { selectAnswerVariant("B") }

        // Minimize / expand Question pane (frees space for Answer pane)
        binding.btnMinimizeQuestion.setOnClickListener {
            isQuestionMinimized = !isQuestionMinimized
            prefs.edit().putBoolean("question_minimized", isQuestionMinimized).apply()
            applyPaneWeightsFromPrefs()
        }

        // Copy full question & TTS buttons
        binding.btnCopyQuestion.setOnClickListener {
            val card = currentCard()
            if (card == null) {
                Toast.makeText(this, "복사할 문제가 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("TSC Question", card.question))
                Toast.makeText(this, "문제 전체가 복사되었습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnTtsQuestion.setOnClickListener {
            currentCard()?.let { speakChinese(it.question) }
        }
        binding.btnTtsAnswer.setOnClickListener {
            val selectedFromAnswer = getSelectedAnswerText()
            if (selectedFromAnswer.isNotEmpty()) {
                speakChinese(selectedFromAnswer)
            } else {
                currentCard()?.let { speakChinese(it.activeAnswer()) }
            }
        }

        // Pane 4: Full Answer Gemini, Natural Revise Gemini, Prev / Next
        binding.btnGeminiFull.setOnClickListener {
            val card = currentCard()
            if (card == null) {
                Toast.makeText(this, "표시할 답안이 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                launchGeminiSearch("${card.activeAnswer()} 병음 뜻 예문")
            }
        }
        binding.btnGeminiRevise.setOnClickListener {
            val card = currentCard()
            if (card == null) {
                Toast.makeText(this, "수정할 답안이 없습니다.", Toast.LENGTH_SHORT).show()
            } else {
                launchGeminiSearch("${card.activeAnswer()} 자연스럽게 수정해줘")
            }
        }
        binding.btnPrev.setOnClickListener { moveCard(-1) }
        binding.btnNext.setOnClickListener { moveCard(+1) }
    }

    private fun currentCard(): FlashCard? {
        return filteredCards.getOrNull(currentIndex)
    }

    private fun moveCard(delta: Int) {
        if (filteredCards.isEmpty()) return
        ttsManager.stop()
        currentIndex = (currentIndex + delta + filteredCards.size) % filteredCards.size
        saveLastCardId()
        renderCurrentCard()
    }

    /**
     * In Random (shuffled) mode, moves ONLY the current card to the very back of both
     * shuffledOrder and filteredCards without touching the relative order of any other card.
     */
    private fun sendCurrentCardToBack() {
        if (!shuffleEnabled) {
            Toast.makeText(this, "랜덤 순서 모드에서만 사용할 수 있습니다. [필터]에서 랜덤 섞기를 켜 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        val card = currentCard() ?: return
        if (filteredCards.size <= 1) {
            Toast.makeText(this, "뒤로 보낼 다른 문항이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        ttsManager.stop()

        // Move only this card's ID to the end of shuffledOrder
        shuffledOrder.remove(card.id)
        shuffledOrder.add(card.id)
        saveFilterSettings()

        // Move only this card to the end of filteredCards; keep currentIndex so next card appears immediately
        filteredCards.removeAt(currentIndex)
        filteredCards.add(card)
        currentIndex = currentIndex.coerceIn(0, filteredCards.lastIndex)

        saveLastCardId()
        renderCurrentCard()
        Toast.makeText(this, "Part ${card.part} · No.${card.no} 문항을 맨 뒤로 보냈습니다.", Toast.LENGTH_SHORT).show()
    }

    // ==================== Per-Part Countdown Timer & Alarm ====================
    private fun getDefaultTimerSeconds(part: Int): Int {
        return when (part) {
            3 -> DEFAULT_TIMER_P3
            4 -> DEFAULT_TIMER_P4
            5 -> DEFAULT_TIMER_P5
            6 -> DEFAULT_TIMER_P6
            7 -> DEFAULT_TIMER_P7
            else -> 30
        }
    }

    private fun getTimerSecondsForPart(part: Int): Int {
        return prefs.getInt("timer_part_$part", getDefaultTimerSeconds(part)).coerceIn(3, 600)
    }

    private fun resetTimerForCurrentCard() {
        partTimer?.cancel()
        partTimer = null
        timerRunning = false
        timerFinished = false
        val part = currentCard()?.part ?: 3
        timerRemainingMs = getTimerSecondsForPart(part) * 1000L
        updateTimerUi()
    }

    private fun onTimerButtonClicked() {
        val card = currentCard() ?: return
        if (timerRunning) {
            partTimer?.cancel()
            partTimer = null
            timerRunning = false
            updateTimerUi()
        } else {
            val startMs = if (timerFinished || timerRemainingMs <= 0L) {
                getTimerSecondsForPart(card.part) * 1000L
            } else {
                timerRemainingMs
            }
            timerFinished = false
            startTimerFrom(startMs)
        }
    }

    private fun startTimerFrom(millis: Long) {
        partTimer?.cancel()
        timerRemainingMs = millis
        timerRunning = true
        timerFinished = false
        updateTimerUi()

        partTimer = object : CountDownTimer(millis, 200L) {
            override fun onTick(millisUntilFinished: Long) {
                timerRemainingMs = millisUntilFinished
                updateTimerUi()
            }

            override fun onFinish() {
                timerRemainingMs = 0L
                timerRunning = false
                timerFinished = true
                partTimer = null
                updateTimerUi()
                triggerTimerAlarm()
                Toast.makeText(this@MainActivity, "⏰ 제한 시간이 종료되었습니다!", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun updateTimerUi() {
        val sec = if (timerFinished || timerRemainingMs <= 0L) {
            0
        } else {
            ceil(timerRemainingMs / 1000.0).toInt()
        }
        val formatted = if (sec >= 60) {
            String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)
        } else {
            "${sec}s"
        }

        val fullSec = getTimerSecondsForPart(currentCard()?.part ?: 3)
        val isPausedMidway = !timerRunning && !timerFinished && sec in 1 until fullSec

        val label = when {
            timerFinished -> "⏰ 0s"
            isPausedMidway -> "⏸ $formatted"
            else -> "⏱ $formatted"
        }

        val (bgColor, txtColor) = when {
            timerFinished || (timerRunning && sec <= 5) -> Color.parseColor("#DC2626") to Color.WHITE
            timerRunning -> Color.parseColor("#1D4ED8") to Color.WHITE
            isPausedMidway -> Color.parseColor("#D97706") to Color.WHITE
            else -> Color.parseColor("#E2E8F0") to ContextCompat.getColor(this, R.color.primary)
        }

        val tint = ColorStateList.valueOf(bgColor)
        listOf(binding.btnTimer, binding.btnTimerPart7).forEach { btn ->
            btn.text = label
            btn.backgroundTintList = tint
            btn.setTextColor(txtColor)
        }
    }

    private fun triggerTimerAlarm() {
        // Gentle double vibration
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0, 260, 140, 260), -1)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 260, 140, 260), -1))
            }
        } catch (_: Exception) {
        }

        // Clear triple-beep alarm tone (non-blocking)
        Thread {
            var tg: ToneGenerator? = null
            try {
                tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                repeat(3) { i ->
                    tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 220)
                    if (i < 2) Thread.sleep(320)
                }
                Thread.sleep(250)
            } catch (_: Exception) {
            } finally {
                try {
                    tg?.release()
                } catch (_: Exception) {
                }
            }
        }.start()
    }

    private fun showTimerSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_timer_settings, null)
        val etP3 = view.findViewById<EditText>(R.id.etTimerPart3)
        val etP4 = view.findViewById<EditText>(R.id.etTimerPart4)
        val etP5 = view.findViewById<EditText>(R.id.etTimerPart5)
        val etP6 = view.findViewById<EditText>(R.id.etTimerPart6)
        val etP7 = view.findViewById<EditText>(R.id.etTimerPart7)

        etP3.setText(getTimerSecondsForPart(3).toString())
        etP4.setText(getTimerSecondsForPart(4).toString())
        etP5.setText(getTimerSecondsForPart(5).toString())
        etP6.setText(getTimerSecondsForPart(6).toString())
        etP7.setText(getTimerSecondsForPart(7).toString())

        AlertDialog.Builder(this)
            .setTitle("⏱️ 파트별 타이머 시간 설정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                val p3 = (etP3.text.toString().toIntOrNull() ?: DEFAULT_TIMER_P3).coerceIn(3, 600)
                val p4 = (etP4.text.toString().toIntOrNull() ?: DEFAULT_TIMER_P4).coerceIn(3, 600)
                val p5 = (etP5.text.toString().toIntOrNull() ?: DEFAULT_TIMER_P5).coerceIn(3, 600)
                val p6 = (etP6.text.toString().toIntOrNull() ?: DEFAULT_TIMER_P6).coerceIn(3, 600)
                val p7 = (etP7.text.toString().toIntOrNull() ?: DEFAULT_TIMER_P7).coerceIn(3, 600)
                prefs.edit()
                    .putInt("timer_part_3", p3)
                    .putInt("timer_part_4", p4)
                    .putInt("timer_part_5", p5)
                    .putInt("timer_part_6", p6)
                    .putInt("timer_part_7", p7)
                    .apply()
                resetTimerForCurrentCard()
                Toast.makeText(this, "파트별 타이머 시간이 저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("기본값 복원") { _, _ ->
                prefs.edit()
                    .putInt("timer_part_3", DEFAULT_TIMER_P3)
                    .putInt("timer_part_4", DEFAULT_TIMER_P4)
                    .putInt("timer_part_5", DEFAULT_TIMER_P5)
                    .putInt("timer_part_6", DEFAULT_TIMER_P6)
                    .putInt("timer_part_7", DEFAULT_TIMER_P7)
                    .apply()
                resetTimerForCurrentCard()
                Toast.makeText(this, "기본 시간(15/25/50/40/90초)으로 복원되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ==================== Bulk Level Change ====================
    private fun showBulkLevelDialog() {
        if (allCards.isEmpty()) {
            Toast.makeText(this, "변경할 문항이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_bulk_level, null)
        val rbFiltered = view.findViewById<RadioButton>(R.id.rbScopeFiltered)
        val rbAll = view.findViewById<RadioButton>(R.id.rbScopeAll)
        val rgTarget = view.findViewById<RadioGroup>(R.id.rgTargetLevel)

        rbFiltered.text = "현재 필터된 문항만 변경 (${filteredCards.size}문항)"
        rbAll.text = "전체 단어장 문항 모두 변경 (${allCards.size}문항)"
        if (filteredCards.isEmpty()) {
            rbFiltered.isEnabled = false
            rbAll.isChecked = true
        }

        AlertDialog.Builder(this)
            .setTitle("🏷️ 레벨 일괄 변경")
            .setView(view)
            .setPositiveButton("일괄 변경") { _, _ ->
                val targetLevel = when (rgTarget.checkedRadioButtonId) {
                    R.id.rbTargetL2 -> 2
                    R.id.rbTargetL3 -> 3
                    R.id.rbTargetL4 -> 4
                    else -> 1
                }
                val scopeFiltered = rbFiltered.isChecked
                val targets = if (scopeFiltered) filteredCards.toList() else allCards.toList()
                if (targets.isEmpty()) {
                    Toast.makeText(this, "변경할 대상 문항이 없습니다.", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                for (card in targets) {
                    card.level = targetLevel
                }
                repository.saveCards(allCards)

                // Keep the changed cards visible if a Level filter was active
                if (selectedLevels.isNotEmpty() && !selectedLevels.contains(targetLevel)) {
                    selectedLevels.clear()
                    selectedLevels.add(targetLevel)
                    saveFilterSettings()
                }
                applyFilters(resetIndex = true)
                Toast.makeText(
                    this,
                    "총 ${targets.size}문항의 레벨을 L${targetLevel}(으)로 일괄 변경했습니다!",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun changeCurrentLevel(delta: Int) {
        val card = currentCard() ?: return
        val newLevel = (card.level + delta).coerceIn(1, 4)
        if (newLevel != card.level) {
            card.level = newLevel
            repository.saveCards(allCards)
            updateLevelBadge(card.level)
            Toast.makeText(this, "레벨이 ${card.levelLabel()}(으)로 변경되었습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showQuickLevelDialog() {
        val card = currentCard() ?: return
        val levels = arrayOf("L1 (처음/미암기)", "L2 (조금 암기)", "L3 (대부분 암기)", "L4 (완벽 암기)")
        AlertDialog.Builder(this)
            .setTitle("레벨 직접 선택 (현재: ${card.levelLabel()})")
            .setSingleChoiceItems(levels, card.level - 1) { dialog, which ->
                card.level = which + 1
                repository.saveCards(allCards)
                updateLevelBadge(card.level)
                dialog.dismiss()
            }
            .setNeutralButton("일괄 변경...") { _, _ -> showBulkLevelDialog() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun updateLevelBadge(level: Int) {
        binding.tvLevelBadge.text = "L$level"
        val colorRes = when (level) {
            1 -> R.color.level_l1
            2 -> R.color.level_l2
            3 -> R.color.level_l3
            else -> R.color.level_l4
        }
        val bg = binding.tvLevelBadge.background as? GradientDrawable
        bg?.setColor(ContextCompat.getColor(this, colorRes))
    }

    private fun renderCurrentCard() {
        highlightedWord = ""
        resetTimerForCurrentCard()

        val card = currentCard()
        if (card == null) {
            binding.tvPartInfo.text = "조건에 맞는 문제 없음"
            binding.tvProgress.text = "0 / 0"
            updateLevelBadge(1)
            binding.tvQuestion.text = "필터 조건에 해당하는 문항이 없습니다. 상단 [필터]에서 Part나 Level을 다시 선택해 주세요."
            binding.tvAnswer.text = ""
            binding.part7TimerBar.visibility = View.GONE
            updateAnswerABButtons(null)
            hideAnswer()
            return
        }

        binding.tvPartInfo.text = "Part ${card.part} · No. ${card.no}"
        binding.tvProgress.text = "${currentIndex + 1} / ${filteredCards.size}"
        updateLevelBadge(card.level)
        applyPaneWeightsFromPrefs()

        updateAnswerABButtons(card)
        val unified = isUnifiedPart7(card)
        binding.part7TimerBar.visibility = if (unified) View.VISIBLE else View.GONE
        if (unified) {
            bindPart7Image(card)
        } else {
            binding.ivPart7Question.setImageDrawable(null)
            renderQuestionText(card.question)
        }
        renderAnswerText(card.activeAnswer())

        // Always start with question/picture visible until tapped once
        hideAnswer()
    }

    private fun isUnifiedPart7(card: FlashCard?): Boolean {
        return card != null && (card.part == 7 || card.hasImage())
    }

    private fun bindPart7Image(card: FlashCard) {
        if (card.hasImage()) {
            val file = repository.getImageFile(card.imageFile)
            if (file.exists()) {
                val opts = BitmapFactory.Options().apply { inPreferredConfig = android.graphics.Bitmap.Config.RGB_565 }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
                if (bmp != null) {
                    binding.ivPart7Question.setImageBitmap(bmp)
                    binding.tvPart7ImageHint.text = "👆 그림을 터치하면 모범 답안이 보입니다"
                    return
                }
            }
        }
        binding.ivPart7Question.setImageDrawable(null)
        binding.tvPart7ImageHint.text = "그림이 없는 7부분 문항입니다 (터치하여 답안 보기)"
    }

    private fun revealAnswer() {
        isAnswerVisible = true
        val unified = isUnifiedPart7(currentCard())
        binding.answerMask.visibility = View.GONE
        binding.part7ImageContainer.visibility = View.GONE
        binding.answerScrollWrapper.visibility = View.VISIBLE
        binding.tvPart7BackToImage.visibility = if (unified) View.VISIBLE else View.GONE
        binding.btnToggleAnswer.text = if (unified) "🖼️ 그림" else "숨기기"
    }

    private fun hideAnswer() {
        isAnswerVisible = false
        val unified = isUnifiedPart7(currentCard())
        binding.answerScrollWrapper.visibility = View.GONE
        binding.tvPart7BackToImage.visibility = View.GONE
        if (unified) {
            binding.answerMask.visibility = View.GONE
            binding.part7ImageContainer.visibility = View.VISIBLE
            binding.btnToggleAnswer.text = "답안보기"
        } else {
            binding.part7ImageContainer.visibility = View.GONE
            binding.answerMask.visibility = View.VISIBLE
            binding.btnToggleAnswer.text = "보기"
        }
    }

    private val answerSelectionCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(Menu.NONE, MENU_ID_TTS_SELECTION, 0, "🔊 선택 듣기")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, MENU_ID_GEMINI_SEARCH, 1, "✨ 제미나이 검색")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, MENU_ID_DECK_SEARCH, 2, "🔍 단어장 검색")
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val selected = getSelectedAnswerText()
            return when (item.itemId) {
                MENU_ID_TTS_SELECTION -> {
                    if (selected.isNotEmpty()) {
                        speakChinese(selected)
                    } else {
                        Toast.makeText(this@MainActivity, "들을 구간을 먼저 드래그해 선택해 주세요.", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                MENU_ID_GEMINI_SEARCH -> {
                    if (selected.isNotEmpty()) {
                        launchGeminiSearch("$selected 병음 뜻 예문")
                    } else {
                        Toast.makeText(this@MainActivity, "검색할 구간을 먼저 드래그해 선택해 주세요.", Toast.LENGTH_SHORT).show()
                    }
                    mode.finish()
                    true
                }
                MENU_ID_DECK_SEARCH -> {
                    if (selected.isNotEmpty()) {
                        showSearchDialog(selected)
                    }
                    mode.finish()
                    true
                }
                else -> false
            }
        }

        override fun onDestroyActionMode(mode: ActionMode) {}
    }

    private fun getSelectedAnswerText(): String {
        val text = binding.tvAnswer.text ?: return ""
        val start = binding.tvAnswer.selectionStart
        val end = binding.tvAnswer.selectionEnd
        if (start < 0 || end < 0 || start == end) return ""
        val min = minOf(start, end).coerceIn(0, text.length)
        val max = maxOf(start, end).coerceIn(0, text.length)
        return text.subSequence(min, max).toString().trim()
    }

    private fun selectAnswerVariant(variant: String) {
        val card = currentCard() ?: return
        if (variant == "B" && !card.hasAnswerB()) {
            Toast.makeText(this, "이 문항에는 답안(B)가 등록되어 있지 않습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        if (card.selectedAnswer != variant) {
            card.selectedAnswer = variant
            repository.saveCards(allCards)
            ttsManager.stop()
            updateAnswerABButtons(card)
            renderAnswerText(card.activeAnswer())
            Toast.makeText(this, "답안($variant)을 선택했습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateAnswerABButtons(card: FlashCard?) {
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.primary))
        val inactiveBg = ColorStateList.valueOf(Color.parseColor("#F1F5F9"))
        val activeText = Color.WHITE
        val inactiveText = ContextCompat.getColor(this, R.color.text_secondary)

        if (card == null) {
            binding.btnAnswerA.backgroundTintList = inactiveBg
            binding.btnAnswerA.setTextColor(inactiveText)
            binding.btnAnswerB.backgroundTintList = inactiveBg
            binding.btnAnswerB.setTextColor(inactiveText)
            binding.btnAnswerB.alpha = 0.4f
            return
        }

        val isB = (card.selectedAnswer == "B" && card.hasAnswerB())
        binding.btnAnswerA.backgroundTintList = if (!isB) activeBg else inactiveBg
        binding.btnAnswerA.setTextColor(if (!isB) activeText else inactiveText)

        binding.btnAnswerB.backgroundTintList = if (isB) activeBg else inactiveBg
        binding.btnAnswerB.setTextColor(if (isB) activeText else inactiveText)
        binding.btnAnswerB.alpha = if (card.hasAnswerB()) 1.0f else 0.35f
    }

    private fun applyHighlightSpannable(text: String): CharSequence {
        if (highlightedWord.isNotEmpty() && text.contains(highlightedWord, ignoreCase = true)) {
            val ssb = SpannableStringBuilder(text)
            val highlightColor = ContextCompat.getColor(this, R.color.highlight_word)
            var idx = text.indexOf(highlightedWord, ignoreCase = true)
            while (idx >= 0) {
                ssb.setSpan(
                    BackgroundColorSpan(highlightColor),
                    idx,
                    idx + highlightedWord.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                idx = text.indexOf(highlightedWord, idx + highlightedWord.length, ignoreCase = true)
            }
            return ssb
        }
        return text
    }

    private fun renderQuestionText(question: String) {
        binding.tvQuestion.setTextIsSelectable(true)
        binding.tvQuestion.highlightColor = Color.parseColor("#BFDBFE")
        binding.tvQuestion.text = applyHighlightSpannable(question)
    }

    private fun renderAnswerText(answer: String) {
        binding.tvAnswer.customSelectionActionModeCallback = answerSelectionCallback
        binding.tvAnswer.setTextIsSelectable(true)
        binding.tvAnswer.highlightColor = Color.parseColor("#BFDBFE")
        binding.tvAnswer.text = applyHighlightSpannable(answer)
    }

    private fun launchGeminiSearch(query: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Gemini Query", query))
        Toast.makeText(this, "제미나이 검색어 복사됨: $query", Toast.LENGTH_SHORT).show()

        val url = "https://gemini.google.com/app?q=${Uri.encode(query)}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        try {
            startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}"))
            startActivity(fallback)
        }
    }

    private fun speakChinese(text: String) {
        if (text.isBlank()) return
        val started = ttsManager.speak(text)
        if (!started) {
            AlertDialog.Builder(this)
                .setTitle("중국어 TTS 음성 안내")
                .setMessage("기기에 Google 중국어(간체) TTS 음성이 설치되어 있지 않습니다.\n[설정 열기]에서 Google 음성 인식 및 합성(중국어)을 설치하거나, [메뉴 > TTS 음성 설정]에서 Gemini AI 음성을 활성화해 보세요.")
                .setPositiveButton("설정 열기") { _, _ ->
                    try {
                        startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "설정 > 일반 > 글자 읽어주기에서 Google 중국어 음성을 설치해 주세요.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNeutralButton("TTS 설정") { _, _ -> showTtsSettingsDialog() }
                .setNegativeButton("닫기", null)
                .show()
        }
    }

    // ==================== Filtering (Persistent Multi-Part, Multi-Level & Preserved Shuffle) ====================
    private fun applyFilters(resetIndex: Boolean, preferredCardId: String? = null) {
        val availableParts = allCards.map { it.part }.toSet()
        if (selectedParts.isNotEmpty()) {
            selectedParts.retainAll(availableParts)
        }

        filteredCards = allCards.filter { card ->
            val partOk = selectedParts.isEmpty() || selectedParts.contains(card.part)
            val levelOk = selectedLevels.isEmpty() || selectedLevels.contains(card.level)
            partOk && levelOk
        }.toMutableList()

        if (shuffleEnabled) {
            if (shuffledOrder.isEmpty()) {
                shuffledOrder = buildProportionalShuffledOrder()
                saveFilterSettings()
            } else {
                val existingSet = shuffledOrder.toHashSet()
                val missing = allCards.map { it.id }.filter { !existingSet.contains(it) }
                if (missing.isNotEmpty()) {
                    shuffledOrder.addAll(missing)
                    saveFilterSettings()
                }
            }
            val orderMap = shuffledOrder.withIndex().associate { it.value to it.index }
            filteredCards.sortBy { orderMap[it.id] ?: Int.MAX_VALUE }
        } else {
            filteredCards.sortWith(compareBy<FlashCard> { it.part }.thenBy { it.no })
        }

        if (!preferredCardId.isNullOrEmpty()) {
            val found = filteredCards.indexOfFirst { it.id == preferredCardId }
            currentIndex = if (found >= 0) found else 0
        } else if (resetIndex || currentIndex >= filteredCards.size) {
            currentIndex = 0
        }

        val partLabel = if (selectedParts.isEmpty()) "전체 Part" else "Part " + selectedParts.sorted().joinToString(",")
        val levelLabel = if (selectedLevels.isEmpty()) "전체 Level" else selectedLevels.sorted().joinToString(",") { "L$it" }
        val orderLabel = if (shuffleEnabled) " · 비율랜덤" else ""
        binding.tvFilterSummary.text = "필터: $partLabel · $levelLabel$orderLabel"

        saveLastCardId()
        renderCurrentCard()
    }

    // ==================== Full-Deck Search (Question & Answer) ====================
    private fun showSearchDialog(initialQuery: String = "") {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_search, null)
        val etQuery = view.findViewById<EditText>(R.id.etSearchQuery)
        val tvCount = view.findViewById<TextView>(R.id.tvSearchCount)
        val lvResults = view.findViewById<ListView>(R.id.lvSearchResults)

        val matchedCards = mutableListOf<FlashCard>()
        val displayRows = mutableListOf<String>()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, displayRows)
        lvResults.adapter = adapter

        fun updateResults(rawQuery: String) {
            val q = rawQuery.trim()
            matchedCards.clear()
            displayRows.clear()
            if (q.isEmpty()) {
                tvCount.text = "전체 ${allCards.size}문항 중 검색할 단어나 표현을 입력하세요."
            } else {
                for (card in allCards) {
                    val inQ = card.question.contains(q, ignoreCase = true)
                    val inA = card.answer.contains(q, ignoreCase = true)
                    val inB = card.answerB.contains(q, ignoreCase = true)
                    if (inQ || inA || inB) {
                        matchedCards.add(card)
                        val locs = mutableListOf<String>()
                        if (inQ) locs.add("문제")
                        if (inA) locs.add("답안A")
                        if (inB) locs.add("답안B")
                        val where = locs.joinToString("·")
                        val qPreview = if (card.question.length > 34) card.question.substring(0, 34) + "…" else card.question
                        val previewSrc = if (inB && !inA) card.answerB else card.activeAnswer()
                        val aTag = if (inB && !inA) "B" else card.selectedAnswer
                        val aPreview = if (previewSrc.length > 42) previewSrc.substring(0, 42) + "…" else previewSrc
                        displayRows.add("[Part ${card.part} · No.${card.no} | ${card.levelLabel()} | $where]\nQ: $qPreview\n$aTag: $aPreview")
                    }
                }
                tvCount.text = if (matchedCards.isEmpty()) {
                    "'$q' 검색 결과가 없습니다."
                } else {
                    "'$q' 검색 결과: ${matchedCards.size}문항 (터치하면 이동)"
                }
            }
            adapter.notifyDataSetChanged()
        }

        etQuery.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateResults(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val dialog = AlertDialog.Builder(this)
            .setTitle("🔍 전체 단어장 검색")
            .setView(view)
            .setNegativeButton("닫기", null)
            .create()

        lvResults.setOnItemClickListener { _, _, position, _ ->
            val target = matchedCards.getOrNull(position) ?: return@setOnItemClickListener
            val queryStr = etQuery.text.toString().trim()
            dialog.dismiss()

            var filterChanged = false
            if (selectedParts.isNotEmpty() && !selectedParts.contains(target.part)) {
                selectedParts.add(target.part)
                filterChanged = true
            }
            if (selectedLevels.isNotEmpty() && !selectedLevels.contains(target.level)) {
                selectedLevels.add(target.level)
                filterChanged = true
            }
            if (filterChanged) {
                saveFilterSettings()
                Toast.makeText(this, "해당 문항을 표시하도록 필터에 Part ${target.part} / ${target.levelLabel()}을(를) 포함했습니다.", Toast.LENGTH_SHORT).show()
            }

            applyFilters(resetIndex = false, preferredCardId = target.id)
            if (queryStr.isNotEmpty()) {
                val inA = target.answer.contains(queryStr, ignoreCase = true)
                val inB = target.answerB.contains(queryStr, ignoreCase = true)
                if (inB && !inA && target.selectedAnswer != "B") {
                    target.selectedAnswer = "B"
                    repository.saveCards(allCards)
                    updateAnswerABButtons(target)
                } else if (inA && !inB && target.selectedAnswer != "A") {
                    target.selectedAnswer = "A"
                    repository.saveCards(allCards)
                    updateAnswerABButtons(target)
                }
                highlightedWord = queryStr
                renderQuestionText(target.question)
                renderAnswerText(target.activeAnswer())
                if ((inA || inB) && !target.question.contains(queryStr, ignoreCase = true)) {
                    revealAnswer()
                }
            }
        }

        if (initialQuery.isNotEmpty()) {
            etQuery.setText(initialQuery)
            etQuery.setSelection(initialQuery.length)
        } else {
            updateResults("")
        }
        dialog.show()
    }

    private fun showFilterDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_filter, null)
        val partContainer = view.findViewById<LinearLayout>(R.id.partCheckboxContainer)
        val levelContainer = view.findViewById<LinearLayout>(R.id.levelCheckboxContainer)
        val cbShuffle = view.findViewById<CheckBox>(R.id.cbShuffle)
        val btnReshuffle = view.findViewById<Button>(R.id.btnReshuffle)
        cbShuffle.isChecked = shuffleEnabled

        var reshuffleRequested = false
        btnReshuffle.setOnClickListener {
            cbShuffle.isChecked = true
            reshuffleRequested = true
            Toast.makeText(this, "Part 비율 균등 랜덤으로 새로 섞습니다. [적용]을 누르세요.", Toast.LENGTH_SHORT).show()
        }

        val totalCardCount = allCards.size.coerceAtLeast(1)
        val availableParts = allCards.map { it.part }.distinct().sorted()
        val partCheckboxes = mutableMapOf<Int, CheckBox>()
        for (p in availableParts) {
            val count = allCards.count { it.part == p }
            val pct = count * 100.0 / totalCardCount
            val cb = CheckBox(this).apply {
                text = String.format(Locale.US, "Part %d (%d문항 · %.1f%%)", p, count, pct)
                isChecked = selectedParts.isEmpty() || selectedParts.contains(p)
            }
            partCheckboxes[p] = cb
            partContainer.addView(cb)
        }

        val levelCheckboxes = mutableMapOf<Int, CheckBox>()
        for (lv in 1..4) {
            val count = allCards.count { it.level == lv }
            val cb = CheckBox(this).apply {
                text = "L$lv (${count}문항)"
                isChecked = selectedLevels.isEmpty() || selectedLevels.contains(lv)
            }
            levelCheckboxes[lv] = cb
            levelContainer.addView(cb)
        }

        AlertDialog.Builder(this)
            .setTitle("Part / Level 학습 필터")
            .setView(view)
            .setPositiveButton("적용") { _, _ ->
                val chosenParts = partCheckboxes.filterValues { it.isChecked }.keys
                selectedParts.clear()
                if (chosenParts.size < availableParts.size) {
                    selectedParts.addAll(chosenParts)
                }

                val chosenLevels = levelCheckboxes.filterValues { it.isChecked }.keys
                selectedLevels.clear()
                if (chosenLevels.size < 4) {
                    selectedLevels.addAll(chosenLevels)
                }

                val wasShuffle = shuffleEnabled
                shuffleEnabled = cbShuffle.isChecked
                if (shuffleEnabled && (reshuffleRequested || !wasShuffle || shuffledOrder.isEmpty())) {
                    shuffledOrder = buildProportionalShuffledOrder()
                }
                saveFilterSettings()
                applyFilters(resetIndex = true)
            }
            .setNeutralButton("전체 초기화") { _, _ ->
                selectedParts.clear()
                selectedLevels.clear()
                shuffleEnabled = false
                shuffledOrder.clear()
                saveFilterSettings()
                applyFilters(resetIndex = true)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    // ==================== Font & Line Spacing Customization Menu ====================
    private fun showFontDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_font, null)
        val tvLabel = view.findViewById<TextView>(R.id.tvFontSizeLabel)
        val seek = view.findViewById<SeekBar>(R.id.seekFontSize)
        val tvLineLabel = view.findViewById<TextView>(R.id.tvLineSpacingLabel)
        val seekLine = view.findViewById<SeekBar>(R.id.seekLineSpacing)
        val rgFamily = view.findViewById<RadioGroup>(R.id.rgFontFamily)
        val cbBold = view.findViewById<CheckBox>(R.id.cbBold)
        val tvPreview = view.findViewById<TextView>(R.id.tvFontPreview)

        var tempSize = fontSizeSp
        var tempLineSpacing = lineSpacingMult
        var tempFamily = fontFamilyIdx
        var tempBold = fontBold

        fun updatePreview() {
            tvLabel.text = "글자 크기: ${tempSize.toInt()}sp"
            tvLineLabel.text = String.format(Locale.US, "줄간 간격: %.1f배", tempLineSpacing)
            tvPreview.textSize = tempSize
            tvPreview.setLineSpacing(0f, tempLineSpacing)
            val baseTf = when (tempFamily) {
                1 -> Typeface.SERIF
                2 -> Typeface.MONOSPACE
                else -> Typeface.SANS_SERIF
            }
            tvPreview.setTypeface(baseTf, if (tempBold) Typeface.BOLD else Typeface.NORMAL)
        }

        seek.progress = (tempSize - 14f).toInt().coerceIn(0, 18)
        seekLine.progress = kotlin.math.round((tempLineSpacing - 1.0f) * 10f).toInt().coerceIn(0, 12)
        when (tempFamily) {
            1 -> rgFamily.check(R.id.rbSerif)
            2 -> rgFamily.check(R.id.rbMono)
            else -> rgFamily.check(R.id.rbSans)
        }
        cbBold.isChecked = tempBold
        updatePreview()

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tempSize = 14f + progress
                updatePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        seekLine.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tempLineSpacing = 1.0f + progress * 0.1f
                updatePreview()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        rgFamily.setOnCheckedChangeListener { _, checkedId ->
            tempFamily = when (checkedId) {
                R.id.rbSerif -> 1
                R.id.rbMono -> 2
                else -> 0
            }
            updatePreview()
        }
        cbBold.setOnCheckedChangeListener { _, isChecked ->
            tempBold = isChecked
            updatePreview()
        }

        AlertDialog.Builder(this)
            .setTitle("폰트 및 줄간 간격 설정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                fontSizeSp = tempSize
                lineSpacingMult = tempLineSpacing
                fontFamilyIdx = tempFamily
                fontBold = tempBold
                prefs.edit()
                    .putFloat("font_size", fontSizeSp)
                    .putFloat("line_spacing", lineSpacingMult)
                    .putInt("font_family", fontFamilyIdx)
                    .putBoolean("font_bold", fontBold)
                    .apply()
                applyFontSettings()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun applyFontSettings() {
        val baseTf = when (fontFamilyIdx) {
            1 -> Typeface.SERIF
            2 -> Typeface.MONOSPACE
            else -> Typeface.SANS_SERIF
        }
        val style = if (fontBold) Typeface.BOLD else Typeface.NORMAL
        binding.tvQuestion.textSize = fontSizeSp
        binding.tvQuestion.setTypeface(baseTf, style)
        binding.tvQuestion.setLineSpacing(0f, lineSpacingMult)

        binding.tvAnswer.textSize = (fontSizeSp - 1f).coerceAtLeast(13f)
        binding.tvAnswer.setTypeface(baseTf, style)
        binding.tvAnswer.setLineSpacing(0f, lineSpacingMult)
    }

    // ==================== Main Menu ====================
    private fun showMainMenuDialog() {
        val ttsModeLabel = if (ttsManager.useGeminiTts && ttsManager.geminiApiKey.isNotBlank()) {
            "Gemini AI (${ttsManager.geminiVoiceName})"
        } else {
            "${ttsManager.activeEngineLabel} · ${ttsManager.speechRate}x"
        }
        val items = arrayOf(
            "⏭ 현재 문항 맨 뒤로 보내기 (랜덤 모드)",
            "🔀 Part 비율대로 다시 섞기 (순서 유지)",
            "🏷️ 레벨 일괄 변경 (현재 필터 / 전체)",
            "⏱️ 파트별 타이머 시간 설정 (${getTimerSecondsForPart(3)}/${getTimerSecondsForPart(4)}/${getTimerSecondsForPart(5)}/${getTimerSecondsForPart(6)}/${getTimerSecondsForPart(7)}초)",
            "🔊 TTS 음성 · 속도 설정 ($ttsModeLabel)",
            "📥 엑셀(.xlsx) 가져오기 (현재 목록 교체 · 모두 L1)",
            "➕ 엑셀(.xlsx) 추가 가져오기 (기존 목록에 추가 · L1)",
            "📤 엑셀(.xlsx) 파일로 내보내기 (레벨 · 7부분 그림 포함)",
            "✏️ 새 문항 직접 추가하기",
            "📝 현재 문항 수정 / 삭제하기",
            "↕️ 4분할 창 크기 기본값으로 초기화",
            "🔄 내장 기본 단어장(Part 3~7 전체) 불러오기"
        )
        AlertDialog.Builder(this)
            .setTitle("TSC 단어장 메뉴")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> sendCurrentCardToBack()
                    1 -> performReshuffle(showToast = true)
                    2 -> showBulkLevelDialog()
                    3 -> showTimerSettingsDialog()
                    4 -> showTtsSettingsDialog()
                    5 -> {
                        pendingImportReplace = true
                        importXlsxLauncher.launch(arrayOf(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "*/*"
                        ))
                    }
                    6 -> {
                        pendingImportReplace = false
                        importXlsxLauncher.launch(arrayOf(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                            "*/*"
                        ))
                    }
                    7 -> exportXlsxLauncher.launch("TSC_단어장_내보내기.xlsx")
                    8 -> showAddOrEditCardDialog(null)
                    9 -> currentCard()?.let { showAddOrEditCardDialog(it) }
                        ?: Toast.makeText(this, "수정할 문항이 없습니다.", Toast.LENGTH_SHORT).show()
                    10 -> resetPaneWeights()
                    11 -> {
                        AlertDialog.Builder(this)
                            .setTitle("내장 기본 단어장 불러오기")
                            .setMessage("앱에 내장된 최신 Part 3~7 전체(7부분 4컷 그림 포함)로 목록을 교체할까요? (모든 문항이 L1로 초기화됩니다)")
                            .setPositiveButton("불러오기") { _, _ ->
                                val bundled = repository.loadBundledDefault()
                                if (bundled.isNotEmpty()) {
                                    allCards = bundled
                                    shuffledOrder.clear()
                                    repository.saveCards(allCards)
                                    saveFilterSettings()
                                    applyFilters(resetIndex = true)
                                    Toast.makeText(this, "총 ${allCards.size}문항(7부분 그림 포함)을 불러왔습니다!", Toast.LENGTH_LONG).show()
                                }
                            }
                            .setNegativeButton("취소", null)
                            .show()
                    }
                }
            }
            .show()
    }

    // ==================== Natural TTS Voice & Gemini AI TTS Settings ====================
    private fun showTtsSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_tts_settings, null)
        val tvStatus = view.findViewById<TextView>(R.id.tvTtsEngineStatus)
        val spRate = view.findViewById<Spinner>(R.id.spTtsRate)
        val spGoogleVoice = view.findViewById<Spinner>(R.id.spGoogleVoice)
        val cbGemini = view.findViewById<CheckBox>(R.id.cbUseGeminiTts)
        val etApiKey = view.findViewById<EditText>(R.id.etGeminiApiKey)
        val spGeminiVoice = view.findViewById<Spinner>(R.id.spGeminiVoice)
        val btnPreview = view.findViewById<Button>(R.id.btnTtsPreview)

        tvStatus.text = "엔진: ${ttsManager.activeEngineLabel} · 현재 음성: ${ttsManager.getCurrentVoiceDisplayName()}"

        val rateLabels = listOf("0.7x (느리게)", "0.85x (조금 느리게)", "0.9x (권장)", "1.0x (보통)", "1.15x (약간 빠르게)", "1.3x (빠르게)")
        val rates = floatArrayOf(0.7f, 0.85f, 0.9f, 1.0f, 1.15f, 1.3f)
        spRate.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, rateLabels)
        val curRateIdx = rates.indexOfFirst { kotlin.math.abs(it - ttsManager.speechRate) < 0.04f }.coerceAtLeast(2)
        spRate.setSelection(curRateIdx)

        val googleVoices = ttsManager.getAvailableChineseVoices()
        val voiceNames = mutableListOf("")
        val voiceLabels = mutableListOf("자동 선택 (최고 음질 신경망 음성)")
        for (v in googleVoices) {
            voiceNames.add(v.name)
            voiceLabels.add(ttsManager.formatVoiceLabel(v))
        }
        spGoogleVoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, voiceLabels)
        val savedVoiceIdx = voiceNames.indexOf(ttsManager.preferredVoiceName).coerceAtLeast(0)
        spGoogleVoice.setSelection(savedVoiceIdx)

        cbGemini.isChecked = ttsManager.useGeminiTts
        etApiKey.setText(ttsManager.geminiApiKey)

        spGeminiVoice.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            NaturalTtsManager.GEMINI_VOICES
        )
        val curGemIdx = NaturalTtsManager.GEMINI_VOICES.indexOf(ttsManager.geminiVoiceName).coerceAtLeast(0)
        spGeminiVoice.setSelection(curGemIdx)

        fun applyDialogValues() {
            ttsManager.speechRate = rates[spRate.selectedItemPosition.coerceIn(0, rates.lastIndex)]
            ttsManager.preferredVoiceName = voiceNames[spGoogleVoice.selectedItemPosition.coerceIn(0, voiceNames.lastIndex)]
            ttsManager.useGeminiTts = cbGemini.isChecked
            ttsManager.geminiApiKey = etApiKey.text.toString().trim()
            ttsManager.geminiVoiceName = NaturalTtsManager.GEMINI_VOICES[
                spGeminiVoice.selectedItemPosition.coerceIn(0, NaturalTtsManager.GEMINI_VOICES.lastIndex)
            ]
        }

        btnPreview.setOnClickListener {
            applyDialogValues()
            speakChinese("谢谢！昨天理发师给我剪了个特别精神的发型，我自己也挺满意的。")
        }

        AlertDialog.Builder(this)
            .setTitle("🔊 중국어 TTS 음성 설정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                applyDialogValues()
                Toast.makeText(this, "TTS 음성 설정이 저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showAddOrEditCardDialog(existing: FlashCard?) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_edit_card, null)
        val etPart = view.findViewById<EditText>(R.id.etPart)
        val etNo = view.findViewById<EditText>(R.id.etNo)
        val etQuestion = view.findViewById<EditText>(R.id.etQuestion)
        val etAnswer = view.findViewById<EditText>(R.id.etAnswer)
        val etAnswerB = view.findViewById<EditText>(R.id.etAnswerB)

        if (existing != null) {
            etPart.setText(existing.part.toString())
            etNo.setText(existing.no.toString())
            etQuestion.setText(existing.question)
            if (existing.part == 7 || existing.hasImage()) {
                etQuestion.hint = "문제 (7부분 그림 문항은 비워두어도 됩니다)"
            }
            etAnswer.setText(existing.answer)
            etAnswerB.setText(existing.answerB)
        } else {
            val defaultPart = currentCard()?.part ?: 3
            val nextNo = (allCards.filter { it.part == defaultPart }.maxOfOrNull { it.no } ?: 0) + 1
            etPart.setText(defaultPart.toString())
            etNo.setText(nextNo.toString())
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "새 문항 추가 (최초 L1)" else "문항 수정")
            .setView(view)
            .setPositiveButton("저장") { _, _ ->
                val part = etPart.text.toString().toIntOrNull() ?: 3
                val no = etNo.text.toString().toIntOrNull() ?: 1
                val q = etQuestion.text.toString().trim()
                val a = etAnswer.text.toString().trim()
                val b = etAnswerB.text.toString().trim()
                val isImageOrPart7 = (part == 7) || (existing != null && existing.hasImage())
                if ((!isImageOrPart7 && q.isEmpty()) || (a.isEmpty() && b.isEmpty())) {
                    val msg = if (isImageOrPart7) {
                        "답안(A 또는 B)을 하나 이상 입력해 주세요."
                    } else {
                        "문제와 답안(A)을 모두 입력해 주세요."
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val targetId: String
                if (existing == null) {
                    val newCard = FlashCard(part = part, no = no, question = q, answer = a, level = 1, answerB = b)
                    allCards.add(newCard)
                    targetId = newCard.id
                } else {
                    existing.part = part
                    existing.no = no
                    existing.question = q
                    existing.answer = a
                    existing.answerB = b
                    if (b.isBlank()) existing.selectedAnswer = "A"
                    targetId = existing.id
                }
                repository.saveCards(allCards)
                applyFilters(resetIndex = false, preferredCardId = targetId)
                Toast.makeText(this, "저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)

        if (existing != null) {
            builder.setNeutralButton("삭제") { _, _ ->
                allCards.removeAll { it.id == existing.id }
                shuffledOrder.removeAll { it == existing.id }
                repository.saveCards(allCards)
                saveFilterSettings()
                applyFilters(resetIndex = false)
                Toast.makeText(this, "문항이 삭제되었습니다.", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun importExcelFromUri(uri: Uri, replace: Boolean) {
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                val imported = XlsxHelper.readCards(input, repository.imageDir)
                if (imported.isEmpty()) {
                    Toast.makeText(this, "엑셀 파일에서 문항을 찾지 못했습니다. (Part, No., Question, Answer 열 확인)", Toast.LENGTH_LONG).show()
                    return
                }
                if (replace) {
                    allCards = imported.toMutableList()
                    shuffledOrder.clear()
                } else {
                    allCards.addAll(imported)
                }
                repository.saveCards(allCards)
                saveFilterSettings()
                applyFilters(resetIndex = true)
                Toast.makeText(this, "${imported.size}개 문항을 성공적으로 불러왔습니다!", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "엑셀 불러오기 오류: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun exportExcelToUri(uri: Uri) {
        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                val imgCount = XlsxHelper.writeCards(output, allCards, repository.imageDir)
                val msg = if (imgCount > 0) {
                    "총 ${allCards.size}개 문항(그림 ${imgCount}장 포함)을 엑셀(.xlsx)로 내보냈습니다!"
                } else {
                    "총 ${allCards.size}개 문항을 엑셀(.xlsx)로 내보냈습니다!"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "엑셀 내보내기 오류: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ==================== Draggable 4-Pane Resizing & Question Minimize ====================
    private fun applyPaneWeightsFromPrefs() {
        val w1 = prefs.getFloat("w_pane1", 1.35f)
        val w2 = prefs.getFloat("w_pane2", 2.35f)
        val w3 = prefs.getFloat("w_pane3", 4.20f)
        val w4 = prefs.getFloat("w_pane4", 2.10f)

        setPaneWeight(binding.pane1, w1)
        setPaneWeight(binding.pane4, w4)

        val unifiedPart7 = isUnifiedPart7(currentCard())
        if (unifiedPart7) {
            binding.pane2.visibility = View.GONE
            binding.divider23.visibility = View.GONE
            setPaneWeight(binding.pane3, w3 + w2)
            return
        }
        binding.pane2.visibility = View.VISIBLE

        val hdrLp = binding.questionHeader.layoutParams as LinearLayout.LayoutParams
        val density = resources.displayMetrics.density
        if (isQuestionMinimized) {
            binding.scrollQuestion.visibility = View.GONE
            binding.divider23.visibility = View.GONE
            binding.btnMinimizeQuestion.text = "🔽 펼치기"
            hdrLp.bottomMargin = 0
            binding.questionHeader.layoutParams = hdrLp

            val p2Lp = binding.pane2.layoutParams as LinearLayout.LayoutParams
            p2Lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
            p2Lp.weight = 0f
            binding.pane2.layoutParams = p2Lp

            setPaneWeight(binding.pane3, w3 + w2)
        } else {
            binding.scrollQuestion.visibility = View.VISIBLE
            binding.divider23.visibility = View.VISIBLE
            binding.btnMinimizeQuestion.text = "🔼 접기"
            hdrLp.bottomMargin = (4 * density).toInt()
            binding.questionHeader.layoutParams = hdrLp

            setPaneWeight(binding.pane2, w2)
            setPaneWeight(binding.pane3, w3)
        }
    }

    private fun resetPaneWeights() {
        isQuestionMinimized = false
        prefs.edit()
            .putBoolean("question_minimized", false)
            .putFloat("w_pane1", 1.35f)
            .putFloat("w_pane2", 2.35f)
            .putFloat("w_pane3", 4.20f)
            .putFloat("w_pane4", 2.10f)
            .apply()
        applyPaneWeightsFromPrefs()
        Toast.makeText(this, "4개 창 크기가 기본값으로 초기화되었습니다.", Toast.LENGTH_SHORT).show()
    }

    private fun setPaneWeight(view: View, weight: Float) {
        val lp = view.layoutParams as LinearLayout.LayoutParams
        lp.height = 0
        lp.weight = weight
        view.layoutParams = lp
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragDividers() {
        attachDivider(binding.divider12, binding.pane1, binding.pane2, "w_pane1", "w_pane2", minTop = 0.9f, minBottom = 1.2f)
        attachDivider(binding.divider23, binding.pane2, binding.pane3, "w_pane2", "w_pane3", minTop = 1.2f, minBottom = 1.5f)
        attachDivider(binding.divider34, binding.pane3, binding.pane4, "w_pane3", "w_pane4", minTop = 1.5f, minBottom = 1.4f)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDivider(
        handle: View,
        topPane: View,
        bottomPane: View,
        topKey: String,
        bottomKey: String,
        minTop: Float,
        minBottom: Float
    ) {
        var lastY = 0f
        handle.setOnTouchListener { _, event ->
            if ((isQuestionMinimized || isUnifiedPart7(currentCard())) && (handle == binding.divider12 || handle == binding.divider23)) {
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - lastY
                    lastY = event.rawY
                    val totalHeight = (binding.rootContainer.height.toFloat()).coerceAtLeast(1f)
                    val totalWeight = getPaneWeight(binding.pane1) +
                        getPaneWeight(binding.pane2) +
                        getPaneWeight(binding.pane3) +
                        getPaneWeight(binding.pane4)
                    val deltaWeight = (dy / totalHeight) * totalWeight

                    val curTop = getPaneWeight(topPane)
                    val curBottom = getPaneWeight(bottomPane)
                    val sum = curTop + curBottom
                    val newTop = (curTop + deltaWeight).coerceIn(minTop, sum - minBottom)
                    val newBottom = sum - newTop

                    setPaneWeight(topPane, newTop)
                    setPaneWeight(bottomPane, newBottom)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val saveTop = if ((isQuestionMinimized || isUnifiedPart7(currentCard())) && topKey == "w_pane3") {
                        (getPaneWeight(topPane) - prefs.getFloat("w_pane2", 2.35f)).coerceAtLeast(1.5f)
                    } else {
                        getPaneWeight(topPane)
                    }
                    prefs.edit()
                        .putFloat(topKey, saveTop)
                        .putFloat(bottomKey, getPaneWeight(bottomPane))
                        .apply()
                    true
                }
                else -> false
            }
        }
    }

    private fun getPaneWeight(view: View): Float {
        return (view.layoutParams as LinearLayout.LayoutParams).weight
    }
}
