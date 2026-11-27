package com.livevideotranslator.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.sqrt

class FloatingSubtitleService : Service() {

    private data class AudioJob(
        val pcmData: ByteArray,
        val isFinal: Boolean,
        val utteranceId: Long
    )

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayCard: View? = null
    private var params: WindowManager.LayoutParams? = null

    private var tvEnglish: TextView? = null
    private var tvArabic: TextView? = null

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var audioRecordJob: Job? = null
    private var processingJob: Job? = null

    private val jobQueue = ArrayDeque<AudioJob>()
    private val queueLock = Any()
    private val queueSignal = Channel<Unit>(Channel.CONFLATED)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(Dispatchers.IO)

    // أحجام الخط للتبديل السريع عند النقر المزدوج (صغير / متوسط / كبير)
    private val fontSizes = floatArrayOf(14f, 17f, 21f)
    private var fontIndex = 1

    // مستويات الشفافية لرؤية الفيديو بوضوح تام (شبه شفاف / عالي الشفافية / داكن)
    private val opacityLevels = floatArrayOf(0.75f, 0.40f, 0.95f)
    private var opacityIndex = 0

    private val autoShrinkRunnable = Runnable {
        tvArabic?.text = "🟢"
        tvEnglish?.visibility = View.GONE
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification(hasMediaProjection = false)
        setupOverlayView()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("EXTRA_RESULT_CODE", 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("EXTRA_RESULT_DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("EXTRA_RESULT_DATA")
        }

        val hasProjection = resultCode != 0 && resultData != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        startForegroundNotification(hasMediaProjection = hasProjection)

        startProcessingWorker()

        if (hasProjection && resultData != null) {
            startInternalAudioCapture(resultCode, resultData)
        } else {
            startMicrophoneCapture()
        }

        // تدفئة مسبقة للاتصال بشبكة الترجمة ومحرك Groq لتقليل التأخير عند بدء الفيديو
        serviceScope.launch(Dispatchers.IO) {
            try {
                ArabicTranslator.translate("warmup")
                val key = AppConfig.getGroqKey(this@FloatingSubtitleService)
                if (key.isNotEmpty()) {
                    GroqTranscriber.warmUp(key)
                }
            } catch (e: Exception) {}
        }

        return START_STICKY
    }

    private fun startForegroundNotification(hasMediaProjection: Boolean) {
        val channelId = "floating_subtitle_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "شريط الترجمة الفورية للشاشة",
                NotificationManager.IMPORTANCE_HIGH
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("مترجم الفيديوهات الفوري")
            .setContentText("شريط الترجمة يعمل فوق الشاشة بنقاء رقمي ⚡")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasMediaProjection) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1001, notification)
        }
    }

    private fun setupOverlayView() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            return
        }

        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            overlayView = LayoutInflater.from(this).inflate(R.layout.layout_floating_subtitle, null)

            overlayCard = overlayView?.findViewById(R.id.overlayCard)
            tvEnglish = overlayView?.findViewById(R.id.tvEnglish)
            tvArabic = overlayView?.findViewById(R.id.tvArabic)

            // ضبط الحجم والشفافية الافتراضية
            tvArabic?.textSize = fontSizes[fontIndex]
            overlayCard?.alpha = opacityLevels[opacityIndex]

            overlayView?.findViewById<ImageView>(R.id.btnClose)?.setOnClickListener {
                stopSelf()
            }

            val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }

            // العرض والارتفاع WRAP_CONTENT ليكون حجم الشريط "عقد الكلام تماماً"!
            params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = 160 // يظهر في الثلث العلوي ويمكن سحبه لأي مكان
            }

            setupGestureAndDrag()
            windowManager?.addView(overlayView, params)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun setupGestureAndDrag() {
        // كاشف الإيماءات: نقر مزدوج لتغيير الحجم، ضغط مطول لتغيير الشفافية لرؤية الفيديو بوضوح
        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                fontIndex = (fontIndex + 1) % fontSizes.size
                tvArabic?.textSize = fontSizes[fontIndex]
                Toast.makeText(this@FloatingSubtitleService, "تغيير حجم الخط: ${fontSizes[fontIndex].toInt()}sp", Toast.LENGTH_SHORT).show()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                opacityIndex = (opacityIndex + 1) % opacityLevels.size
                overlayCard?.alpha = opacityLevels[opacityIndex]
                val pct = (opacityLevels[opacityIndex] * 100).toInt()
                Toast.makeText(this@FloatingSubtitleService, "شفافية الخلفية: $pct%", Toast.LENGTH_SHORT).show()
            }
        })

        // سحب الشريط وتحريكه في أي مكان على الشاشة باللمس
        overlayView?.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                gestureDetector.onTouchEvent(event)

                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params?.x ?: 0
                        initialY = params?.y ?: 0
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params?.x = initialX + (event.rawX - initialTouchX).toInt()
                        params?.y = initialY + (event.rawY - initialTouchY).toInt()
                        try {
                            windowManager?.updateViewLayout(overlayView, params)
                        } catch (e: Exception) {}
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun releaseAudioRecorder() {
        audioRecordJob?.cancel()
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startInternalAudioCapture(resultCode: Int, resultData: Intent) {
        try {
            releaseAudioRecorder()
            try { mediaProjection?.stop() } catch (_: Exception) {}
            mediaProjection = null

            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)

            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mediaProjection = null
                }
            }, Handler(Looper.getMainLooper()))

            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

            audioRecord = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(audioFormat)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 16000))
                .build()

            audioRecord?.startRecording()
            startAudioProcessingLoop(isInternal = true)
        } catch (e: Exception) {
            e.printStackTrace()
            startMicrophoneCapture()
        }
    }

    private fun startMicrophoneCapture() {
        try {
            releaseAudioRecorder()
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                maxOf(minBuf * 2, 16000)
            )
            audioRecord?.startRecording()
            startAudioProcessingLoop(isInternal = false)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun enqueueAudioJob(pcmData: ByteArray, isFinal: Boolean, utteranceId: Long) {
        synchronized(queueLock) {
            val it = jobQueue.iterator()
            while (it.hasNext()) {
                val item = it.next()
                if (isFinal) {
                    // استبدال التحديثات المؤقتة لنفس الجملة بالنسخة النهائية الكاملة
                    if (!item.isFinal && item.utteranceId == utteranceId) {
                        it.remove()
                    }
                } else {
                    // الإبقاء على أحدث تحديث مؤقت فقط لمنع تراكم أي تأخير
                    if (!item.isFinal) {
                        it.remove()
                    }
                }
            }
            while (jobQueue.size >= 5) {
                jobQueue.removeFirst()
            }
            jobQueue.addLast(AudioJob(pcmData, isFinal, utteranceId))
        }
        queueSignal.trySend(Unit)
    }

    private fun startProcessingWorker() {
        processingJob?.cancel()
        processingJob = serviceScope.launch {
            var lastCommittedPrompt = ""
            var lastDisplayedSource = ""

            for (signal in queueSignal) {
                while (isActive) {
                    val job = synchronized(queueLock) {
                        if (jobQueue.isEmpty()) null else jobQueue.removeFirst()
                    } ?: break

                    val groqKey = AppConfig.getGroqKey(this@FloatingSubtitleService)
                    val lang = AppConfig.getSourceLang(this@FloatingSubtitleService)

                    val sourceText = GroqTranscriber.transcribe(
                        pcmAudio = job.pcmData,
                        apiKey = groqKey,
                        lang = lang,
                        prompt = lastCommittedPrompt
                    )

                    if (sourceText.length >= 2) {
                        if (!sourceText.equals(lastDisplayedSource, ignoreCase = true)) {
                            val arText = ArabicTranslator.translate(sourceText)
                            if (arText.isNotEmpty() && ArabicTranslator.containsArabic(arText)) {
                                lastDisplayedSource = sourceText
                                mainHandler.post {
                                    // النص الأصفر يجب أن يكون دائماً ترجمة عربية فقط
                                    tvArabic?.text = arText

                                    // النص الأصلي يظهر فقط إذا تم تفعيل الوضع المزدوج
                                    if (AppConfig.isBilingual(this@FloatingSubtitleService)) {
                                        tvEnglish?.text = sourceText
                                        tvEnglish?.visibility = View.VISIBLE
                                    } else {
                                        tvEnglish?.visibility = View.GONE
                                    }

                                    mainHandler.removeCallbacks(autoShrinkRunnable)
                                    mainHandler.postDelayed(autoShrinkRunnable, 6000)
                                }
                            }
                        }

                        if (job.isFinal) {
                            lastCommittedPrompt = if (lastCommittedPrompt.isEmpty()) {
                                sourceText
                            } else {
                                "$lastCommittedPrompt $sourceText"
                            }.takeLast(160).trim()
                        }
                    }
                }
            }
        }
    }

    private fun startAudioProcessingLoop(isInternal: Boolean) {
        audioRecordJob?.cancel()
        audioRecordJob = serviceScope.launch {
            val recorder = audioRecord ?: return@launch
            val buffer = ShortArray(800) // 50ms لكل إطار صوتي عند 16kHz
            val preSpeechBuffer = ArrayDeque<ByteArray>()
            val utteranceStream = ByteArrayOutputStream()

            var isSpeaking = false
            var silenceFrames = 0
            var activeVoiceFrames = 0
            var utteranceMs = 0
            var lastInterimMs = 0
            var utteranceId = 0L

            // عتبة ضوضاء تكيفية تلتقط الصوت حتى لو كان منخفضاً جداً وتتجاهل الهمهمة الثابتة
            val minFloor = if (isInternal) 0.00010 else 0.0025
            val maxFloor = if (isInternal) 0.015 else 0.04
            var noiseFloor = if (isInternal) 0.00015 else 0.004
            var minRmsInWindow = 1.0
            var windowFrameCount = 0

            while (isActive && recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    var sum = 0.0
                    for (i in 0 until read) {
                        val v = buffer[i].toDouble()
                        sum += v * v
                    }
                    val rms = sqrt(sum / read) / 32768.0

                    val byteChunk = ByteArray(read * 2)
                    for (i in 0 until read) {
                        byteChunk[i * 2] = (buffer[i].toInt() and 0xff).toByte()
                        byteChunk[i * 2 + 1] = ((buffer[i].toInt() shr 8) and 0xff).toByte()
                    }

                    // تحديث خط الأساس للضوضاء تلقائياً كل ~2 ثانية من أدنى مستوى طاقة
                    if (rms < minRmsInWindow) minRmsInWindow = rms
                    windowFrameCount++
                    if (windowFrameCount >= 40) {
                        noiseFloor = (0.7 * noiseFloor + 0.3 * minRmsInWindow).coerceIn(minFloor, maxFloor)
                        minRmsInWindow = 1.0
                        windowFrameCount = 0
                    }

                    val threshold = maxOf(if (isInternal) 0.00030 else 0.008, noiseFloor * 2.8)

                    if (!isSpeaking) {
                        preSpeechBuffer.addLast(byteChunk)
                        while (preSpeechBuffer.size > 5) { // احتفاظ بـ 250ms قبل بداية الكلمة
                            preSpeechBuffer.removeFirst()
                        }

                        if (rms > threshold) {
                            isSpeaking = true
                            utteranceId++
                            utteranceStream.reset()
                            for (pre in preSpeechBuffer) {
                                utteranceStream.write(pre)
                            }
                            utteranceStream.write(byteChunk)
                            utteranceMs = (preSpeechBuffer.size + 1) * 50
                            activeVoiceFrames = 1
                            silenceFrames = 0
                            lastInterimMs = 0
                        } else {
                            noiseFloor = (0.92 * noiseFloor + 0.08 * rms).coerceIn(minFloor, maxFloor)
                        }
                    } else {
                        utteranceStream.write(byteChunk)
                        utteranceMs += 50

                        if (rms > threshold * 0.65) {
                            silenceFrames = 0
                            activeVoiceFrames++
                        } else {
                            silenceFrames++
                        }

                        // إرسال تحديث حي متنامي كل ~900ms (يحافظ على سياق الجملة من أولها فلا تنقطع الكلمات!)
                        if (utteranceMs - lastInterimMs >= 900 &&
                            utteranceMs < 3200 &&
                            silenceFrames < 4 &&
                            activeVoiceFrames >= 4
                        ) {
                            enqueueAudioJob(utteranceStream.toByteArray(), isFinal = false, utteranceId = utteranceId)
                            lastInterimMs = utteranceMs
                        }

                        // إنهاء واعتماد الجملة عند صمت 300ms أو استراحة نفس بعد 2.8s أو الحد الأقصى 3.8s
                        val endBySilence = silenceFrames >= 6
                        val endBySoftPause = utteranceMs >= 2800 && silenceFrames >= 2
                        val endByMaxLen = utteranceMs >= 3800

                        if (endBySilence || endBySoftPause || endByMaxLen) {
                            val fullBytes = utteranceStream.toByteArray()
                            if (activeVoiceFrames >= 3 && utteranceMs >= 350) {
                                enqueueAudioJob(fullBytes, isFinal = true, utteranceId = utteranceId)
                            }

                            if (!endBySilence && fullBytes.size > 8000) {
                                // إذا استمر الحديث دون توقف، نحتفظ بآخر 250ms كجسر انتقال للجملة التالية
                                val overlapSize = minOf(8000, fullBytes.size)
                                val overlap = fullBytes.copyOfRange(fullBytes.size - overlapSize, fullBytes.size)
                                utteranceId++
                                utteranceStream.reset()
                                utteranceStream.write(overlap)
                                utteranceMs = 250
                                activeVoiceFrames = 2
                                silenceFrames = 0
                                lastInterimMs = 0
                            } else {
                                isSpeaking = false
                                utteranceStream.reset()
                                preSpeechBuffer.clear()
                                utteranceMs = 0
                                activeVoiceFrames = 0
                                silenceFrames = 0
                                lastInterimMs = 0
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        audioRecordJob?.cancel()
        processingJob?.cancel()
        queueSignal.close()
        mainHandler.removeCallbacksAndMessages(null)

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {}
        audioRecord = null

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {}
        mediaProjection = null

        if (overlayView != null && windowManager != null) {
            try {
                windowManager?.removeView(overlayView)
            } catch (e: Exception) {}
        }
    }
}
