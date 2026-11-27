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

object GroqTranscriber {
    // استخدام ConnectionPool لإبقاء الاتصال مفتوحاً (HTTP/2 Keep-Alive) وتوفير 300ms من وقت الـ TLS Handshake
    private val client = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    // قائمة الهلوسات الشائعة التي يولدها Whisper أثناء الصمت أو الموسيقى
    private val HALLUCINATIONS = setOf(
        "thank you", "thank you very much", "thanks for watching", "thank you for watching",
        "thanks", "bye", "bye-bye", "goodbye", "you", "yeah", "okay", "ok",
        "gracias", "muchas gracias", "gracias por ver", "suscríbete", "suscribete",
        "subtitles by", "amara.org", "adios", "hola", "mbc 뉴스",
        "please subscribe", "subscribe", "silence"
    )

    /**
     * تضخيم رقمي ذكي (Auto-Gain Control) للصوت المنخفض جداً مع رفض الصمت التام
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
        // تجاهل الصمت التام أو الضجيج الميت حتى لا تتوهم Whisper كلمات مثل "شكراً لك"
        if (maxAmp < 25 || rms < 0.00012) return null

        // إذا كان صوت الهاتف/الفيديو واطئاً جداً، نضخمه رقمياً بوضوح دون تشويه
        if (maxAmp < 18000) {
            val gain = minOf(18000.0 / maxAmp, 35.0)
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

    fun transcribe(
        pcmAudio: ByteArray,
        apiKey: String,
        lang: String = "auto",
        prompt: String = ""
    ): String {
        if (pcmAudio.isEmpty() || apiKey.isEmpty()) return ""

        val cleanPcm = normalizePcm(pcmAudio) ?: return ""

        try {
            val wavBytes = createWavFile(cleanPcm, 16000, 1)
            val audioBody = wavBytes.toRequestBody("audio/wav".toMediaTypeOrNull())

            val builder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "audio.wav", audioBody)
                .addFormDataPart("model", "whisper-large-v3-turbo")
                .addFormDataPart("temperature", "0.0")
                .addFormDataPart("response_format", "verbose_json")

            // إذا تم اختيار لغة محددة (إنجليزي أو إسباني) نمررها، وإلا يكتشفها النموذج تلقائياً
            if (lang.isNotEmpty() && lang != "auto") {
                builder.addFormDataPart("language", lang)
            }

            // تمرير الجملة السابقة كسياق يحافظ على استمرارية المعنى ودقة الكلمات
            if (prompt.isNotEmpty()) {
                builder.addFormDataPart("prompt", prompt)
            }

            val requestBody = builder.build()

            val request = Request.Builder()
                .url("https://api.groq.com/openai/v1/audio/transcriptions")
                .header("Authorization", "Bearer $apiKey")
                .post(requestBody)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return ""
                val body = response.body?.string() ?: return ""
                val json = JSONObject(body)
                val duration = json.optDouble("duration", 0.0)
                val detectedLang = json.optString("language", "").lowercase()
                val segments = json.optJSONArray("segments")

                // إذا لم ترجع مقاطع، نفحص النص المباشر مع حماية الهلوسات
                if (segments == null || segments.length() == 0) {
                    val raw = json.optString("text", "").trim()
                    val low = raw.lowercase().trim('.', ' ', '!', '?', ',', '،', '؛')
                    if (low in HALLUCINATIONS || low.length <= 1) return ""
                    return raw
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

                    // تجاهل المقاطع الصامتة أو المشكوك في دقتها إحصائياً
                    if (noSpeech > 0.6 || avgLogProb < -0.95 || compressionRatio > 2.4) {
                        continue
                    }

                    val low = segText.lowercase().trim('.', ' ', '!', '?', ',', '،', '؛')
                    if (low.isEmpty() || (low.length <= 1 && low != "i" && low != "a")) {
                        continue
                    }

                    // القضاء التام على هلوسة "Thank you." / "شكراً لك" التي تظهر في الفراغات
                    val isWeirdTimestamp = (duration > 0.0 && endTs > duration * 2.2)
                    if (low in HALLUCINATIONS && (isWeirdTimestamp || duration < 1.3 || avgLogProb < -0.25)) {
                        continue
                    }
                    if (isWeirdTimestamp && avgLogProb < -0.25) {
                        continue
                    }

                    // في الوضع التلقائي، رفض الهلوسات بلغات بعيدة تماماً وضعيفة الاحتمال
                    if (lang == "auto" && detectedLang.isNotEmpty() &&
                        detectedLang !in setOf("english", "spanish", "en", "es") &&
                        avgLogProb < -0.45
                    ) {
                        continue
                    }

                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(segText)
                }

                val finalText = sb.toString().trim()
                // منع تكرار نص الـ prompt نفسه إذا كان الصوت ضعيفاً
                if (prompt.isNotEmpty() && finalText.equals(prompt.trim(), ignoreCase = true)) {
                    return ""
                }
                return finalText
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return ""
    }
}
