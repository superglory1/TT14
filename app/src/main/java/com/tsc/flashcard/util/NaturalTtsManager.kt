package com.tsc.flashcard.util

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors

/**
 * High-quality Chinese TTS manager:
 * 1) Automatically prefers Google Speech Services (com.google.android.tts) over robotic OEM engines,
 *    auto-selects the highest-quality neural Mandarin (zh-CN) voice, normalizes Chinese punctuation,
 *    and chunks long answers by sentence with natural breathing pauses.
 * 2) Optionally supports Gemini Native AI TTS (gemini-2.5-flash-preview-tts) when the user supplies
 *    a Google AI Studio API key, with local PCM audio caching for instant replay and automatic fallback.
 */
class NaturalTtsManager(
    private val context: Context,
    private val onStatusToast: (String) -> Unit
) {
    companion object {
        const val GOOGLE_TTS_ENGINE = "com.google.android.tts"
        val GEMINI_VOICES = listOf("Kore", "Aoede", "Puck", "Charon", "Zephyr")
        private const val SAMPLE_RATE = 24000
    }

    private val prefs = context.getSharedPreferences("tsc_prefs", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private var tts: TextToSpeech? = null
    private var audioTrack: AudioTrack? = null
    private var triedFallback = false
    private var activeRequestId = 0L

    var isReady: Boolean = false
        private set

    var activeEngineLabel: String = "초기화 중..."
        private set

    var speechRate: Float
        get() = prefs.getFloat("tts_rate", 0.9f)
        set(value) {
            prefs.edit().putFloat("tts_rate", value).apply()
            tts?.setSpeechRate(value)
        }

    var preferredVoiceName: String
        get() = prefs.getString("tts_voice_name", "").orEmpty()
        set(value) {
            prefs.edit().putString("tts_voice_name", value).apply()
            applyPreferredVoice()
        }

    var useGeminiTts: Boolean
        get() = prefs.getBoolean("use_gemini_tts", false)
        set(value) {
            prefs.edit().putBoolean("use_gemini_tts", value).apply()
        }

    var geminiApiKey: String
        get() = prefs.getString("gemini_tts_api_key", "").orEmpty()
        set(value) {
            prefs.edit().putString("gemini_tts_api_key", value.trim()).apply()
        }

    var geminiVoiceName: String
        get() = prefs.getString("gemini_tts_voice", "Kore").orEmpty().ifBlank { "Kore" }
        set(value) {
            prefs.edit().putString("gemini_tts_voice", value).apply()
        }

    private val cacheDir: File
        get() = File(context.cacheDir, "gemini_tts_cache").apply { if (!exists()) mkdirs() }

    init {
        initEngine(preferGoogle = true)
    }

    private fun initEngine(preferGoogle: Boolean) {
        tts?.stop()
        tts?.shutdown()
        isReady = false

        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                val ok = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED)
                if (ok) {
                    isReady = true
                    tts?.setSpeechRate(speechRate)
                    tts?.setPitch(1.0f)
                    applyPreferredVoice()
                    activeEngineLabel = if (preferGoogle) "Google 신경망 TTS" else "시스템 기본 TTS"
                } else if (preferGoogle && !triedFallback) {
                    triedFallback = true
                    initEngine(preferGoogle = false)
                } else {
                    isReady = false
                    activeEngineLabel = "중국어 음성 미설치"
                }
            } else if (preferGoogle && !triedFallback) {
                triedFallback = true
                initEngine(preferGoogle = false)
            } else {
                isReady = false
                activeEngineLabel = "TTS 초기화 실패"
            }
        }

        tts = try {
            if (preferGoogle) {
                TextToSpeech(context, listener, GOOGLE_TTS_ENGINE)
            } else {
                TextToSpeech(context, listener)
            }
        } catch (_: Exception) {
            triedFallback = true
            TextToSpeech(context, listener)
        }
    }

    fun getAvailableChineseVoices(): List<Voice> {
        val voices = try {
            tts?.voices?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        return voices
            .filter { v ->
                val lang = v.locale?.language?.lowercase(Locale.US).orEmpty()
                val country = v.locale?.country?.uppercase(Locale.US).orEmpty()
                val name = v.name.lowercase(Locale.US)
                (lang == "zh" || lang == "cmn") &&
                    (country == "CN" || country.isEmpty() || name.contains("cmn-cn") || name.contains("zh-cn"))
            }
            .sortedByDescending { scoreVoice(it) }
    }

    private fun scoreVoice(v: Voice): Int {
        var score = 0
        val name = v.name.lowercase(Locale.US)
        when {
            v.quality >= Voice.QUALITY_VERY_HIGH -> score += 120
            v.quality >= Voice.QUALITY_HIGH -> score += 80
            v.quality >= Voice.QUALITY_NORMAL -> score += 40
        }
        if (name.contains("network")) score += 45
        if (name.contains("-x-")) score += 30
        if (name.contains("cmn-cn")) score += 20
        if (name.contains("neural") || name.contains("wavenet")) score += 35
        if (v.locale?.country.equals("CN", ignoreCase = true)) score += 15
        if (name.contains("legacy") || name.contains("compact")) score -= 40
        return score
    }

    private fun applyPreferredVoice() {
        val engine = tts ?: return
        val chineseVoices = getAvailableChineseVoices()
        if (chineseVoices.isEmpty()) return

        val saved = preferredVoiceName
        val chosen = if (saved.isNotEmpty()) {
            chineseVoices.firstOrNull { it.name == saved } ?: chineseVoices.first()
        } else {
            chineseVoices.first()
        }
        try {
            engine.voice = chosen
        } catch (_: Exception) {
        }
    }

    fun getCurrentVoiceDisplayName(): String {
        val v = try { tts?.voice } catch (_: Exception) { null }
        return if (v != null) formatVoiceLabel(v) else "자동 선택"
    }

    fun formatVoiceLabel(v: Voice): String {
        val q = when {
            v.quality >= Voice.QUALITY_VERY_HIGH -> "최고음질"
            v.quality >= Voice.QUALITY_HIGH -> "고음질"
            else -> "표준"
        }
        val net = if (v.isNetworkConnectionRequired) "온라인 신경망" else "오프라인"
        return "${v.name} ($q · $net)"
    }

    fun stop() {
        activeRequestId++
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        stopAudioTrack()
    }

    private fun stopAudioTrack() {
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        executor.shutdownNow()
    }

    fun speak(rawText: String): Boolean {
        val cleaned = preprocessChineseText(rawText)
        if (cleaned.isBlank()) return false

        stop()
        val reqId = ++activeRequestId

        if (useGeminiTts && geminiApiKey.isNotBlank()) {
            speakViaGeminiApi(cleaned, reqId)
            return true
        }
        return speakViaSystemTts(cleaned)
    }

    private fun speakViaSystemTts(cleaned: String): Boolean {
        if (!isReady) return false
        val engine = tts ?: return false
        engine.setSpeechRate(speechRate)
        engine.setPitch(1.0f)
        applyPreferredVoice()

        val chunks = splitIntoNaturalChunks(cleaned)
        val ts = System.currentTimeMillis()
        chunks.forEachIndexed { idx, chunk ->
            val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            engine.speak(chunk, mode, null, "tsc_${ts}_$idx")
            if (idx < chunks.lastIndex) {
                engine.playSilentUtterance(160L, TextToSpeech.QUEUE_ADD, "tsc_pause_${ts}_$idx")
            }
        }
        return true
    }

    private fun speakViaGeminiApi(text: String, reqId: Long) {
        val apiKey = geminiApiKey
        val voice = geminiVoiceName
        val rate = speechRate

        executor.execute {
            try {
                val cacheFile = File(cacheDir, "${sha256("$voice|$text")}.pcm")
                val pcmBytes = if (cacheFile.exists() && cacheFile.length() > 0) {
                    cacheFile.readBytes()
                } else {
                    val fetched = fetchGeminiTtsPcm(apiKey, voice, text)
                    if (fetched != null && fetched.isNotEmpty()) {
                        try {
                            cacheFile.writeBytes(fetched)
                        } catch (_: Exception) {
                        }
                    }
                    fetched
                }

                if (reqId != activeRequestId) return@execute

                if (pcmBytes != null && pcmBytes.isNotEmpty()) {
                    playPcmBytes(pcmBytes, rate, reqId)
                } else {
                    mainHandler.post {
                        if (reqId == activeRequestId) {
                            onStatusToast("Gemini 음성 연결 실패 → Google 신경망 TTS로 재생합니다.")
                            speakViaSystemTts(text)
                        }
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (reqId == activeRequestId) {
                        onStatusToast("Gemini 음성 오류(${e.message?.take(30)}) → Google TTS로 재생합니다.")
                        speakViaSystemTts(text)
                    }
                }
            }
        }
    }

    private fun fetchGeminiTtsPcm(apiKey: String, voiceName: String, text: String): ByteArray? {
        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12000
            readTimeout = 25000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", "请用自然、标准、亲切的中文普通话朗读以下内容：\n$text"))
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseModalities", JSONArray().put("AUDIO"))
                put("speechConfig", JSONObject().apply {
                    put("voiceConfig", JSONObject().apply {
                        put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName))
                    })
                })
            })
        }

        conn.outputStream.use { os ->
            os.write(payload.toString().toByteArray(Charsets.UTF_8))
        }

        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            return null
        }

        val responseText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        conn.disconnect()

        val root = JSONObject(responseText)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val parts = candidates.getJSONObject(0)
            .optJSONObject("content")
            ?.optJSONArray("parts") ?: return null

        for (i in 0 until parts.length()) {
            val inlineData = parts.getJSONObject(i).optJSONObject("inlineData")
            val b64 = inlineData?.optString("data").orEmpty()
            if (b64.isNotEmpty()) {
                return Base64.decode(b64, Base64.DEFAULT)
            }
        }
        return null
    }

    private fun playPcmBytes(pcm: ByteArray, rate: Float, reqId: Long) {
        stopAudioTrack()
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf * 2)
            .build()

        try {
            val params = PlaybackParams().setSpeed(rate.coerceIn(0.6f, 1.5f))
            track.playbackParams = params
        } catch (_: Exception) {
        }

        audioTrack = track
        track.play()

        var offset = 0
        val chunkSize = 4096
        while (offset < pcm.size && reqId == activeRequestId) {
            val len = minOf(chunkSize, pcm.size - offset)
            val written = track.write(pcm, offset, len)
            if (written <= 0) break
            offset += written
        }

        if (reqId == activeRequestId) {
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {
            }
            if (audioTrack === track) audioTrack = null
        }
    }

    private fun preprocessChineseText(raw: String): String {
        return raw.trim()
            // Remove markdown/decoration symbols that confuse TTS
            .replace(Regex("[*_`~#]"), "")
            // Normalize ASCII punctuation to full-width Chinese punctuation for natural pauses & prosody
            .replace(",", "，")
            .replace("?", "？")
            .replace("!", "！")
            .replace(";", "；")
            .replace(":", "：")
            // Replace standalone '.' after CJK with Chinese full stop '。'
            .replace(Regex("([\\u4E00-\\u9FFF])\\."), "$1。")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun splitIntoNaturalChunks(text: String): List<String> {
        if (text.length <= 55) return listOf(text)
        val result = mutableListOf<String>()
        val buf = StringBuilder()
        for (ch in text) {
            buf.append(ch)
            if (ch == '。' || ch == '！' || ch == '？' || ch == '；' || ch == '\n') {
                val seg = buf.toString().trim()
                if (seg.isNotEmpty()) result.add(seg)
                buf.setLength(0)
            }
        }
        val tail = buf.toString().trim()
        if (tail.isNotEmpty()) result.add(tail)
        return if (result.isEmpty()) listOf(text) else result
    }

    private fun sha256(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
    }
}
