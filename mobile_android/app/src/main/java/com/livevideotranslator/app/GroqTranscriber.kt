package com.livevideotranslator.app

import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.sqrt

data class TranscriptionResult(
    val text: String,
    val langCode: String = "auto"
)

object GroqTranscriber {
    // استخدام ConnectionPool لإبقاء الاتصال مفتوحاً (HTTP/2 Keep-Alive) وتوفير 300ms من وقت الـ TLS Handshake
    private val client = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    // قائمة الهلوسات الشائعة بالإنجليزية والإسبانية (مثل: شكراً لك / أوه خوانا / من من)
    private val HALLUCINATIONS = setOf(
        "thank you", "thank you very much", "thanks for watching", "thank you for watching",
        "thanks", "bye", "bye-bye", "goodbye", "you", "yeah", "okay", "ok", "oh", "ah", "eh", "mm", "mmm",
        "gracias", "muchas gracias", "gracias por ver", "gracias por ver el video", "gracias por acompañarnos",
        "suscríbete", "suscribete", "por favor suscríbete", "dale like", "hasta la próxima", "nos vemos",
        "subtitles by", "subtítulos realizados por", "subtítulos por", "traducido por", "amara.org",
        "adios", "adiós", "hola", "mbc 뉴스", "please subscribe", "subscribe", "silence", "música", "musica",
        "oh juana", "oh juan", "juana", "juan", "de de", "de", "y", "o", "en", "el", "la", "un"
    )

    private val ISOLATED_NOISE_WORDS = setOf(
        "de", "y", "o", "en", "el", "la", "los", "las", "un", "una", "a", "que", "se",
        "oh", "ah", "eh", "mm", "hmm", "juana", "juan", "you", "bye"
    )

    private fun normalizeTextForCheck(raw: String): String {
        return raw.replace(Regex("[¡!¿?.,،؛:\\-\"'♪🎶\\[\\]\\(\\)]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase()
    }

    private fun isHallucinationOrLoop(
        segText: String,
        avgLogProb: Double,
        duration: Double,
        endTs: Double
    ): Boolean {
        val clean = normalizeTextForCheck(segText)
        if (clean.isEmpty() || (clean.length <= 1 && clean != "i" && clean != "a")) return true

        val words = clean.split(" ").filter { it.isNotEmpty() }
        if (words.isEmpty()) return true

        // 1. كشف التكرار العشوائي في الإسبانية مثل: "de de" (من من) أو "sí sí sí" أو "la la la"
        if (words.size >= 2 && words.distinct().size == 1 && words[0].length <= 4) {
            return true
        }
        for (i in 0 until words.size - 2) {
            if (words[i] == words[i + 1] && words[i + 1] == words[i + 2]) {
                return true
            }
        }

        // 2. رفض الكلمات الفردية المجردة عديمة المعنى الناتجة عن الضجيج
        if (words.size == 1 && clean in ISOLATED_NOISE_WORDS) {
            return true
        }

        // 3. رفض عبارات الهلوسة المعروفة في الإسبانية والإنجليزية
        if (clean in setOf("oh juana", "oh juan", "de de")) {
            return true
        }
        if (clean.contains("amara.org") || clean.contains("subtítulos") || clean.contains("subtitulos") ||
            clean.contains("subtitles by") || clean.contains("gracias por ver") || clean.contains("thanks for watching")
        ) {
            return true
        }
        if (clean in HALLUCINATIONS && ((duration > 0.0 && endTs > duration * 2.0) || duration < 1.5 || avgLogProb < -0.25)) {
            return true
        }

        // 4. فحص ثقة النموذج الإحصائية (منع تخمينات الموسيقى والصمت)
        if (avgLogProb < -0.72) return true
        if (words.size <= 3 && avgLogProb < -0.55) return true

        return false
    }

    /**
     * تضخيم رقمي ذكي (Auto-Gain Control) للصوت المنخفض جداً مع رفض الضجيج الخافت والهمس الميت
     */
    private fun normalizePcm(pcmData: ByteArray): ByteArray? {
        val sampleCount = pcmData.size / 2
        if (sampleCount < 1600) return null // أقل من 100ms

        var maxAmp = 0
        var sumSq = 0.0
        val samples = ShortArray(sampleCount)
        for (i in 0 until sampleCount) {
            val low = pcmData[i * 2].toInt() and 0xff
            val high = pcmData[i * 2 + 1].toInt()
            val s = ((high shl 8) or low).toShort()
            samples[i] = s
            val absVal = abs(s.toInt())
            if (absVal > maxAmp) maxAmp = absVal
            sumSq += s.toDouble() * s.toDouble()
        }

        val rms = sqrt(sumSq / sampleCount) / 32768.0
        // تجاهل الصمت والضجيج الرقمي المنخفض جداً حتى لا يُضخّم ويسبب هلوسات Whisper
        if (maxAmp < 80 || rms < 0.00030) return null

        // إذا كان صوت الهاتف/الفيديو واطئاً، نضخمه بحد أقصى 15x ليكون واضحاً دون تضخيم التشويش
        if (maxAmp < 16000) {
            val gain = minOf(16000.0 / maxAmp, 15.0)
            val out = ByteArray(pcmData.size)
            for (i in 0 until sampleCount) {
                val boosted = (samples[i] * gain).toInt().coerceIn(-32767, 32767)
                out[i * 2] = (boosted and 0xff).toByte()
                out[i * 2 + 1] = ((boosted shr 8) and 0xff).toByte()
            }
            return out
        }
        return pcmData
    }

    fun createWavFile(pcmData: ByteArray, sampleRate: Int = 16000, channels: Int = 1): ByteArray {
        val totalAudioLen = pcmData.size
        val totalDataLen = totalAudioLen + 36
        val byteRate = 16 * sampleRate * channels / 8

        val header = ByteArray(44)
        header[0] = 'R'.code.toByte()
        header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte()
        header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte()
        header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte()
        header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte()
        header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte()
        header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte()
        header[15] = ' '.code.toByte()
        header[16] = 16
        header[17] = 0
        header[18] = 0
        header[19] = 0
        header[20] = 1
        header[21] = 0
        header[22] = channels.toByte()
        header[23] = 0
        header[24] = (sampleRate and 0xff).toByte()
        header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte()
        header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte()
        header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte()
        header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = (channels * 16 / 8).toByte()
        header[33] = 0
        header[34] = 16
        header[35] = 0
        header[36] = 'd'.code.toByte()
        header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte()
        header[39] = 'a'.code.toByte()
        header[40] = (totalAudioLen and 0xff).toByte()
        header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
        header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
        header[43] = ((totalAudioLen shr 24) and 0xff).toByte()

        val output = ByteArray(44 + pcmData.size)
        System.arraycopy(header, 0, output, 0, 44)
        System.arraycopy(pcmData, 0, output, 44, pcmData.size)
        return output
    }

    /**
     * تدفئة الاتصال بسيرفر Groq عند تشغيل التطبيق لتسريع أول جملة فوراً
     */
    fun warmUp(apiKey: String) {
        if (apiKey.isEmpty()) return
        try {
            val wavBytes = createWavFile(ByteArray(3200), 16000, 1)
            val audioBody = wavBytes.toRequestBody("audio/wav".toMediaTypeOrNull())
            val requestBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "warmup.wav", audioBody)
                .addFormDataPart("model", "whisper-large-v3-turbo")
                .addFormDataPart("response_format", "json")
                .build()
            val request = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .header("Authorization", "Bearer $apiKey")
                .post(requestBody)
                .build()
            client.newCall(request).execute().close()
        } catch (_: Exception) {}
    }

    @Volatile
    private var turboCooldownUntil = 0L

    fun transcribe(
        pcmAudio: ByteArray,
        apiKey: String,
        lang: String = "auto"
    ): TranscriptionResult {
        if (pcmAudio.isEmpty() || apiKey.isEmpty()) return TranscriptionResult("")

        val cleanPcm = normalizePcm(pcmAudio) ?: return TranscriptionResult("")
        val now = System.currentTimeMillis()

        if (now >= turboCooldownUntil) {
            val (res, code) = executeGroqRequest(cleanPcm, apiKey, lang, "whisper-large-v3-turbo")
            if (code == 200) return res
            if (code == 429) {
                turboCooldownUntil = now + 900_000L // انتهى رصيد Turbo اليومي، التحويل لـ whisper-large-v3
            } else if (code != 0) {
                return TranscriptionResult("")
            }
        }

        // محاولة احتياطية عبر whisper-large-v3 (حصة يومية منفصلة)
        val (fallbackRes, _) = executeGroqRequest(cleanPcm, apiKey, lang, "whisper-large-v3")
        return fallbackRes
    }

    private fun executeGroqRequest(
        cleanPcm: ByteArray,
        apiKey: String,
        lang: String,
        modelId: String
    ): Pair<TranscriptionResult, Int> {
        try {
            val wavBytes = createWavFile(cleanPcm, 16000, 1)
            val audioBody = wavBytes.toRequestBody("audio/wav".toMediaTypeOrNull())

            val builder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "audio.wav", audioBody)
                .addFormDataPart("model", modelId)
                .addFormDataPart("temperature", "0.0")
                .addFormDataPart("response_format", "verbose_json")

            // إذا تم اختيار لغة محددة (إنجليزي أو إسباني) نمررها، وإلا يكتشفها النموذج تلقائياً
            if (lang.isNotEmpty() && lang != "auto") {
                builder.addFormDataPart("language", lang)
            }

            val requestBody = builder.build()

            val request = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .header("Authorization", "Bearer $apiKey")
                .post(requestBody)
                .build()

            client.newCall(request).execute().use { response ->
                val code = response.code
                if (!response.isSuccessful) return Pair(TranscriptionResult(""), code)
                val body = response.body?.string() ?: return Pair(TranscriptionResult(""), code)
                val json = JSONObject(body)
                val duration = json.optDouble("duration", 0.0)
                val detectedLang = json.optString("language", "").lowercase()
                val outLangCode = when {
                    lang == "en" || lang == "es" -> lang
                    detectedLang.contains("spanish") || detectedLang == "es" -> "es"
                    detectedLang.contains("english") || detectedLang == "en" -> "en"
                    else -> "auto"
                }

                val segments = json.optJSONArray("segments")

                // إذا لم ترجع مقاطع، نفحص النص المباشر مع حماية الهلوسات
                if (segments == null || segments.length() == 0) {
                    val raw = json.optString("text", "").trim()
                    if (isHallucinationOrLoop(raw, -0.3, duration, duration)) {
                        return Pair(TranscriptionResult(""), 200)
                    }
                    return Pair(TranscriptionResult(raw, outLangCode), 200)
                }

                val sb = StringBuilder()
                for (i in 0 until segments.length()) {
                    val seg = segments.optJSONObject(i) ?: continue
                    val segText = seg.optString("text", "").trim()
                    if (segText.isEmpty()) continue

                    val noSpeech = seg.optDouble("no_speech_prob", 0.0)
                    val avgLogProb = seg.optDouble("avg_logprob", 0.0)
                    val compressionRatio = seg.optDouble("compression_ratio", 1.0)
                    val endTs = seg.optDouble("end", 0.0)

                    // تجاهل المقاطع الصامتة أو المتكررة إحصائياً
                    if (noSpeech > 0.55 || compressionRatio > 2.2) {
                        continue
                    }

                    // في الوضع التلقائي، رفض التخمينات بلغات بعيدة وضعيفة الاحتمال (مثل الويلزية أو الكورية)
                    if (lang == "auto" && detectedLang.isNotEmpty() &&
                        detectedLang !in setOf("english", "spanish", "en", "es") &&
                        avgLogProb < -0.45
                    ) {
                        continue
                    }

                    // فحص الهلوسات والتكرارات الإسبانية والإنجليزية ("Oh, Juana", "De, de", "Thank you")
                    if (isHallucinationOrLoop(segText, avgLogProb, duration, endTs)) {
                        continue
                    }

                    if (duration > 0.0 && endTs > duration * 2.2 && avgLogProb < -0.25) {
                        continue
                    }

                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(segText)
                }

                val finalText = sb.toString().trim()
                if (isHallucinationOrLoop(finalText, -0.2, duration, duration)) {
                    return Pair(TranscriptionResult(""), 200)
                }
                return Pair(TranscriptionResult(finalText, outLangCode), 200)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return Pair(TranscriptionResult(""), 0)
    }
}
