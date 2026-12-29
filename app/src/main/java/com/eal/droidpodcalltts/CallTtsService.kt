package com.eal.droidpodcalltts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * 전화 발신 → 통화 연결 감지(OFFHOOK) → 대기 → 한국어 TTS 낭독 → 종료 시퀀스를 수행하는 포그라운드 서비스.
 *
 * Android 14 호환을 위해 포그라운드 서비스 타입은 mediaPlayback 을 사용한다.
 * (phoneCall 타입은 Android 14+에서 기본 통화 앱 또는 MANAGE_OWN_CALLS 권한이 있어야 시작되므로
 *  일반 앱에서 안전하게 동작하도록 mediaPlayback 타입을 선택했다.)
 *
 * Android 12 보안 정책상 일반 앱은 통화 업링크(송신 음성 채널)에 오디오를 직접 주입할 수 없으므로
 * 이 서비스는 ① 스피커폰 모드 ② 3.5mm 케이블(TRRS 루프백) 모드로 출력 경로만 조정한다.
 */
class CallTtsService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var audioManager: AudioManager
    private lateinit var telephonyManager: TelephonyManager

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var sessionId = 0

    private var started = false
    private var callPlaced = false
    private var callConnected = false
    private var finished = false
    private var stopped = false
    private var foregroundStarted = false

    private var activeNumber = ""
    private var activeText = ""
    private var activeMode = MODE_SPEAKER
    private var activeDelayMs = 4000L
    private var activeRate = 1.0f
    private var totalRepeats = 2
    private var repeatsRemaining = 0
    private var spokenCount = 0

    private var telephonyCallback: Any? = null
    private var legacyListener: PhoneStateListener? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var audioSnapshotTaken = false
    private var originalSpeakerOn = false
    private var savedCommDevice: AudioDeviceInfo? = null
    private var originalMusicVolume = -1
    private var originalVoiceVolume = -1
    private var volumeChanged = false

    private val connectTimeoutRunnable = Runnable {
        if (!stopped && !finished && !callConnected) {
            fail("통화 연결을 ${CONNECT_TIMEOUT_MS / 1000}초 안에 감지하지 못했습니다. USIM 인식 여부와 통화 앱 화면을 확인해 주세요.")
        }
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        telephonyManager = getSystemService(TelephonyManager::class.java)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                log("사용자가 중지를 요청했습니다.", LEVEL_WARN)
                cleanupAndStop("중지됨")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (started) {
                    // 실행 중에 새 요청이 들어오면 기존 시퀀스를 정리하고 처음부터 다시 시작한다.
                    mainHandler.removeCallbacksAndMessages(null)
                    unregisterCallStateListener()
                    releaseTts()
                    restoreAudioState()
                    releaseWakeLock()
                }
                val p = CallParams(
                    number = CallParams.normalizeNumber(intent.getStringExtra(EXTRA_NUMBER) ?: ""),
                    text = (intent.getStringExtra(EXTRA_TEXT) ?: "").trim(),
                    repeatCount = CallParams.clampRepeat(intent.getIntExtra(EXTRA_REPEAT, CallParams.DEFAULT_REPEAT)),
                    delaySeconds = CallParams.clampDelay(intent.getIntExtra(EXTRA_DELAY, CallParams.DEFAULT_DELAY)),
                    mode = CallParams.normalizeMode(intent.getStringExtra(EXTRA_MODE)),
                    rate = CallParams.clampRate(intent.getFloatExtra(EXTRA_RATE, CallParams.DEFAULT_RATE))
                )
                begin(p)
            }
            else -> {
                log("알 수 없는 요청입니다: ${intent?.action}", LEVEL_ERROR)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        if (!stopped) {
            stopped = true
            unregisterCallStateListener()
            releaseTts()
            restoreAudioState()
            releaseWakeLock()
        }
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // 시퀀스 시작
    // ---------------------------------------------------------------------

    private fun resetState() {
        started = false
        callPlaced = false
        callConnected = false
        finished = false
        stopped = false
        ttsReady = false
        repeatsRemaining = 0
        spokenCount = 0
    }

    private fun begin(p: CallParams) {
        resetState()
        sessionId++
        started = true
        activeNumber = p.number
        activeText = p.text
        activeMode = p.mode
        activeDelayMs = p.delaySeconds * 1000L
        activeRate = p.rate
        totalRepeats = p.repeatCount
        repeatsRemaining = p.repeatCount

        startForegroundNotification("전화 발신 준비 중")

        if (activeNumber.isEmpty()) {
            fail("전화번호가 비어 있습니다.")
            return
        }
        if (activeText.isEmpty()) {
            fail("읽어 줄 텍스트가 비어 있습니다.")
            return
        }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            fail("전화 걸기 권한(CALL_PHONE)이 없습니다. 앱에서 [권한 요청]을 눌러 허용해 주세요.")
            return
        }
        val hasPhoneState = ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) {
            log("READ_PHONE_STATE 권한이 없어 통화 연결 상태를 감지하지 못합니다. 발신 후 ${p.delaySeconds}초 뒤 바로 낭독을 시작합니다.", LEVEL_WARN)
        }

        acquireWakeLock()
        updateStatus("TTS 준비 중")
        log("요청 접수: 번호=$activeNumber, 텍스트 ${activeText.length}자, ${totalRepeats}회, 대기 ${p.delaySeconds}초, 모드=$activeMode, 속도 ${formatRate(activeRate)}x")
        initTts()
    }

    // ---------------------------------------------------------------------
    // TTS 초기화
    // ---------------------------------------------------------------------

    private fun initTts() {
        val mySession = sessionId
        val listener = TextToSpeech.OnInitListener { status ->
            mainHandler.post {
                if (stopped || mySession != sessionId) return@post
                if (status == TextToSpeech.SUCCESS) {
                    onTtsReady()
                } else {
                    fail("TTS 초기화에 실패했습니다. 기기의 TTS 엔진(삼성 텍스트 음성 변환 등)을 확인해 주세요.")
                }
            }
        }
        tts = TextToSpeech(applicationContext, listener)
    }

    private fun onTtsReady() {
        val engine = tts
        if (engine == null) {
            fail("TTS 객체를 만들지 못했습니다.")
            return
        }
        val lang = engine.setLanguage(Locale.KOREAN)
        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
            fail("한국어 TTS 데이터가 없습니다. 설정 > 일반(유틸리티) > 텍스트 읽어주기 > TTS 엔진에서 한국어를 설치해 주세요.")
            return
        }
        engine.setSpeechRate(activeRate)
        engine.setPitch(1.0f)
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                // speakNext() 에서 이미 로그를 남긴다.
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    if (!stopped && !finished) onUtteranceDone()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    if (!stopped && !finished) fail("TTS 재생 중 오류가 발생했습니다.")
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    if (!stopped && !finished) fail("TTS 재생 중 오류가 발생했습니다. (코드 $errorCode)")
                }
            }
        })
        ttsReady = true
        log("한국어 TTS 준비 완료", LEVEL_OK)

        registerCallStateListener()
        updateStatus("발신 준비 중")
        placeCall()
    }

    private fun releaseTts() {
        try {
            tts?.stop()
        } catch (e: Exception) {
            // 무시
        }
        try {
            tts?.shutdown()
        } catch (e: Exception) {
            // 무시
        }
        tts = null
        ttsReady = false
    }

    // ---------------------------------------------------------------------
    // 통화 상태 감지
    // ---------------------------------------------------------------------

    private fun registerCallStateListener() {
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            log("통화 상태 감지 권한이 없어 ${activeDelayMs / 1000}초 타이머 방식으로 진행합니다.", LEVEL_WARN)
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        mainHandler.post { handleCallState(state) }
                    }
                }
                telephonyCallback = callback
                telephonyManager.registerTelephonyCallback(ContextCompat.getMainExecutor(this), callback)
                log("통화 상태 감지기 등록 (TelephonyCallback)", LEVEL_INFO)
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Suppress("DEPRECATION")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        mainHandler.post { handleCallState(state) }
                    }
                }
                legacyListener = listener
                @Suppress("DEPRECATION")
                telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                log("통화 상태 감지기 등록 (PhoneStateListener)", LEVEL_INFO)
            }
        } catch (e: SecurityException) {
            log("통화 상태 감지 권한이 없습니다: ${e.message}", LEVEL_WARN)
        } catch (e: Exception) {
            log("통화 상태 감지기 등록 실패: ${e.javaClass.simpleName}", LEVEL_WARN)
        }
    }

    private fun unregisterCallStateListener() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = telephonyCallback
                if (cb is TelephonyCallback) {
                    telephonyManager.unregisterTelephonyCallback(cb)
                }
            } else {
                @Suppress("DEPRECATION")
                val listener = legacyListener
                if (listener != null) {
                    @Suppress("DEPRECATION")
                    telephonyManager.listen(listener, PhoneStateListener.LISTEN_NONE)
                }
            }
        } catch (e: Exception) {
            // 무시
        }
        telephonyCallback = null
        legacyListener = null
    }

    private fun handleCallState(state: Int) {
        if (stopped || finished) return
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (!callConnected) {
                    onCallConnected()
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (callConnected) {
                    log("통화가 종료되었습니다. (상대방 또는 통화 앱에서 종료)", LEVEL_WARN)
                    cleanupAndStop("통화 종료 감지")
                }
            }
            TelephonyManager.CALL_STATE_RINGING -> {
                log("수신 벨이 울리고 있습니다. 이 앱은 발신 전용입니다.", LEVEL_WARN)
            }
        }
    }

    // ---------------------------------------------------------------------
    // 전화 발신
    // ---------------------------------------------------------------------

    private fun placeCall() {
        try {
            val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$activeNumber"))
            callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(callIntent)
            callPlaced = true
            updateStatus("발신 중")
            log("전화 발신: $activeNumber", LEVEL_OK)
            mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
        } catch (e: SecurityException) {
            fail("전화 걸기 권한이 없습니다: ${e.message}")
        } catch (e: Exception) {
            fail("전화 발신을 시작하지 못했습니다: ${e.javaClass.simpleName} ${e.message ?: ""}")
        }
    }

    private fun onCallConnected() {
        callConnected = true
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        updateStatus("통화 연결 감지")
        log("통화 연결 감지(OFFHOOK) — ${activeDelayMs / 1000}초 뒤 낭독을 시작합니다.", LEVEL_OK)
        updateNotification("통화 연결됨 · ${activeDelayMs / 1000}초 대기")

        applyAudioRouting(true)
        // 통화 앱이 통화 연결 직후 오디오 라우팅을 덮어쓸 수 있어 한 번 더 적용한다.
        mainHandler.postDelayed({
            if (!stopped && !finished && callConnected) applyAudioRouting(false)
        }, 700L)

        mainHandler.postDelayed({
            if (!stopped && !finished && callConnected) speakNext()
        }, activeDelayMs)
    }

    // ---------------------------------------------------------------------
    // TTS 낭독
    // ---------------------------------------------------------------------

    private fun speakNext() {
        if (stopped || finished) return
        val engine = tts
        if (engine == null || !ttsReady) {
            fail("TTS가 준비되지 않았습니다.")
            return
        }
        if (repeatsRemaining <= 0) {
            onSpeechFinished()
            return
        }
        repeatsRemaining--
        spokenCount++
        updateStatus("TTS 재생 중 ($spokenCount/$totalRepeats)")
        log("TTS 낭독 시작 ($spokenCount/$totalRepeats, ${activeText.length}자)", LEVEL_OK)
        updateNotification("TTS 낭독 중 ($spokenCount/$totalRepeats)")
        val utteranceId = "calltts-$spokenCount-${System.currentTimeMillis()}"
        val result = engine.speak(activeText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            fail("TTS 재생 요청이 실패했습니다.")
        }
    }

    private fun onUtteranceDone() {
        if (repeatsRemaining > 0) {
            updateStatus("반복 대기")
            log("${REPEAT_GAP_MS}ms 뒤 다시 낭독합니다. (남은 횟수 $repeatsRemaining)")
            mainHandler.postDelayed({
                if (!stopped && !finished) speakNext()
            }, REPEAT_GAP_MS)
        } else {
            onSpeechFinished()
        }
    }

    private fun onSpeechFinished() {
        if (finished || stopped) return
        finished = true
        updateStatus("완료")
        log("TTS 낭독 완료", LEVEL_OK)
        updateNotification("낭독 완료")
        mainHandler.postDelayed({
            if (!stopped) {
                tryEndCall()
                cleanupAndStop("완료")
            }
        }, END_CALL_DELAY_MS)
    }

    private fun tryEndCall() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            val telecom = getSystemService(TelecomManager::class.java)
            val ended = telecom.endCall()
            if (ended) {
                log("통화 종료 요청을 보냈습니다.", LEVEL_OK)
            } else {
                log("통화를 자동으로 종료하지 못했습니다. 통화 앱에서 직접 종료해 주세요.", LEVEL_WARN)
            }
        } catch (e: SecurityException) {
            log("일반 앱은 통화를 강제 종료할 수 없습니다(END_CALL 제한). 통화 앱에서 직접 종료해 주세요.", LEVEL_WARN)
        } catch (e: Exception) {
            log("통화 종료 실패(${e.javaClass.simpleName}). 통화 앱에서 직접 종료해 주세요.", LEVEL_WARN)
        }
    }

    // ---------------------------------------------------------------------
    // 오디오 라우팅 (스피커폰 / 3.5mm 케이블)
    // ---------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun snapshotAudioState() {
        if (audioSnapshotTaken) return
        audioSnapshotTaken = true
        try {
            originalSpeakerOn = audioManager.isSpeakerphoneOn
        } catch (e: Exception) {
            originalSpeakerOn = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                savedCommDevice = audioManager.communicationDevice
            } catch (e: Exception) {
                savedCommDevice = null
            }
        }
        try {
            originalMusicVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (e: Exception) {
            originalMusicVolume = -1
        }
        try {
            originalVoiceVolume = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        } catch (e: Exception) {
            originalVoiceVolume = -1
        }
    }

    private fun applyAudioRouting(announce: Boolean) {
        try {
            snapshotAudioState()
            if (activeMode == MODE_CABLE) {
                disableSpeaker()
                lowerVoiceCallVolumeQuietly(announce)
                raiseMediaVolumeQuietly(announce)
                if (announce) {
                    log("3.5mm 케이블 모드: 이어폰 단자로 출력합니다. 되울림을 줄이려 통화 볼륨을 낮췄습니다.", LEVEL_OK)
                }
            } else {
                enableSpeaker(announce)
                raiseMediaVolumeQuietly(announce)
                raiseVoiceCallVolumeQuietly(announce)
                if (announce) {
                    log("스피커폰 모드: 스피커로 출력합니다. (주변 소음·노이즈 캔슬링으로 음질이 떨어질 수 있음)", LEVEL_OK)
                }
            }
        } catch (e: Exception) {
            log("오디오 라우팅 조정 실패: ${e.javaClass.simpleName} ${e.message ?: ""}", LEVEL_WARN)
        }
    }

    @Suppress("DEPRECATION")
    private fun enableSpeaker(announce: Boolean) {
        var ok = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) {
                    ok = audioManager.setCommunicationDevice(speaker)
                }
            } catch (e: Exception) {
                if (announce) log("setCommunicationDevice 실패: ${e.javaClass.simpleName}", LEVEL_WARN)
            }
        }
        try {
            audioManager.isSpeakerphoneOn = true
            ok = true
        } catch (e: Exception) {
            if (announce) log("스피커폰 설정 실패: ${e.javaClass.simpleName}", LEVEL_WARN)
        }
        if (announce && !ok) {
            log("스피커폰 전환에 실패했습니다. 통화 화면에서 [스피커] 버튼을 직접 눌러 주세요.", LEVEL_WARN)
        }
    }

    @Suppress("DEPRECATION")
    private fun disableSpeaker() {
        try {
            audioManager.isSpeakerphoneOn = false
        } catch (e: Exception) {
            // 무시
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val headset = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                }
                if (headset != null) {
                    audioManager.setCommunicationDevice(headset)
                } else {
                    audioManager.clearCommunicationDevice()
                }
            } catch (e: Exception) {
                // 무시
            }
        }
    }

    private fun raiseMediaVolumeQuietly(announce: Boolean) {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
            volumeChanged = true
        } catch (e: Exception) {
            if (announce) log("미디어 볼륨 자동 조절 실패 — 볼륨 버튼으로 최대로 올려 주세요.", LEVEL_WARN)
        }
    }

    private fun raiseVoiceCallVolumeQuietly(announce: Boolean) {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0)
            volumeChanged = true
        } catch (e: Exception) {
            if (announce) log("통화 볼륨 자동 조절 실패 — 볼륨 버튼으로 통화 음량을 최대로 올려 주세요.", LEVEL_WARN)
        }
    }

    private fun lowerVoiceCallVolumeQuietly(announce: Boolean) {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val quiet = maxOf(1, max / 6)
            audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, quiet, 0)
            volumeChanged = true
        } catch (e: Exception) {
            if (announce) log("통화 볼륨 자동 낮춤 실패 — 볼륨 버튼으로 통화 음량을 낮춰 주세요.", LEVEL_WARN)
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreAudioState() {
        if (!audioSnapshotTaken) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val device = savedCommDevice
                if (device != null) {
                    audioManager.setCommunicationDevice(device)
                } else if (activeMode == MODE_SPEAKER) {
                    audioManager.clearCommunicationDevice()
                }
            } catch (e: Exception) {
                // 무시
            }
        }
        try {
            if (activeMode == MODE_SPEAKER) {
                audioManager.isSpeakerphoneOn = originalSpeakerOn
            }
        } catch (e: Exception) {
            // 무시
        }
        if (volumeChanged) {
            try {
                if (originalMusicVolume >= 0) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, originalMusicVolume, 0)
                }
            } catch (e: Exception) {
                // 무시
            }
            try {
                if (originalVoiceVolume >= 0) {
                    audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, originalVoiceVolume, 0)
                }
            } catch (e: Exception) {
                // 무시
            }
        }
        audioSnapshotTaken = false
        volumeChanged = false
    }

    // ---------------------------------------------------------------------
    // 포그라운드 알림
    // ---------------------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "전화 TTS 상태", NotificationManager.IMPORTANCE_LOW)
            channel.description = "전화 발신과 TTS 낭독 상태를 표시합니다."
            channel.setShowBadge(false)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val contentPending = PendingIntent.getActivity(
            this,
            1001,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPending = PendingIntent.getService(
            this,
            1002,
            Intent(this, CallTtsService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle("전화 TTS 낭독")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPending)
            .addAction(0, "중지", stopPending)
            .build()
    }

    private fun startForegroundNotification(contentText: String) {
        val notification = buildNotification(contentText)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } catch (e: Exception) {
            log("포그라운드 서비스 시작 실패: ${e.javaClass.simpleName} ${e.message ?: ""}", LEVEL_WARN)
        }
    }

    private fun updateNotification(contentText: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(contentText))
        } catch (e: Exception) {
            // 무시
        }
    }

    // ---------------------------------------------------------------------
    // 상태/로그 브로드캐스트 (MainActivity 로그창으로 전달)
    // ---------------------------------------------------------------------

    private fun log(message: String, level: String = LEVEL_INFO) {
        Log.d(TAG, message)
        val i = Intent(ACTION_LOG)
            .setPackage(packageName)
            .putExtra(EXTRA_LOG_MESSAGE, message)
            .putExtra(EXTRA_LOG_LEVEL, level)
        sendBroadcast(i)
    }

    private fun updateStatus(status: String) {
        val i = Intent(ACTION_LOG)
            .setPackage(packageName)
            .putExtra(EXTRA_STATUS, status)
        sendBroadcast(i)
    }

    private fun fail(message: String) {
        log(message, LEVEL_ERROR)
        updateStatus("오류")
        cleanupAndStop("오류")
    }

    private fun cleanupAndStop(finalStatus: String) {
        if (stopped) return
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        unregisterCallStateListener()
        releaseTts()
        restoreAudioState()
        releaseWakeLock()
        updateStatus(finalStatus)
        if (finalStatus != "오류") {
            log("서비스 종료: $finalStatus", LEVEL_OK)
        } else {
            log("서비스 종료: 오류", LEVEL_ERROR)
        }
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        stopSelf()
    }

    // ---------------------------------------------------------------------
    // 화면 꺼짐 방지
    // ---------------------------------------------------------------------

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidPodCallTTS:CallTts")
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = lock
        } catch (e: Exception) {
            log("화면 꺼짐 방지 잠금을 얻지 못했습니다: ${e.javaClass.simpleName}", LEVEL_WARN)
        }
    }

    private fun releaseWakeLock() {
        try {
            val lock = wakeLock
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        } catch (e: Exception) {
            // 무시
        }
        wakeLock = null
    }

    private fun formatRate(rate: Float): String = String.format(Locale.US, "%.1f", rate)

    companion object {
        private const val TAG = "CallTtsService"

        const val ACTION_START = "com.eal.droidpodcalltts.action.START"
        const val ACTION_STOP = "com.eal.droidpodcalltts.action.STOP"
        const val ACTION_LOG = "com.eal.droidpodcalltts.action.LOG"

        const val EXTRA_NUMBER = "number"
        const val EXTRA_TEXT = "text"
        const val EXTRA_REPEAT = "repeat"
        const val EXTRA_DELAY = "delay"
        const val EXTRA_MODE = "mode"
        const val EXTRA_RATE = "rate"

        const val EXTRA_LOG_MESSAGE = "log_message"
        const val EXTRA_LOG_LEVEL = "log_level"
        const val EXTRA_STATUS = "status"

        const val LEVEL_INFO = "info"
        const val LEVEL_OK = "ok"
        const val LEVEL_WARN = "warn"
        const val LEVEL_ERROR = "error"

        const val MODE_SPEAKER = "speaker"
        const val MODE_CABLE = "cable"

        private const val CHANNEL_ID = "calltts_status"
        private const val NOTIFICATION_ID = 2001
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val REPEAT_GAP_MS = 1_200L
        private const val END_CALL_DELAY_MS = 1_200L
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L

        fun createStartIntent(context: Context, params: CallParams): Intent {
            return Intent(context, CallTtsService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_NUMBER, params.number)
                .putExtra(EXTRA_TEXT, params.text)
                .putExtra(EXTRA_REPEAT, params.repeatCount)
                .putExtra(EXTRA_DELAY, params.delaySeconds)
                .putExtra(EXTRA_MODE, params.mode)
                .putExtra(EXTRA_RATE, params.rate)
        }
    }
}
