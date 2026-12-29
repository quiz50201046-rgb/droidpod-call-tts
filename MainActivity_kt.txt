package com.eal.droidpodcalltts

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * DroidPodCallTTS 메인 화면.
 *
 * 진입 경로 1 (수동): 화면에서 번호·텍스트를 입력하고 "전화 걸고 TTS 낭독" 버튼을 누른다.
 * 진입 경로 2 (DroidPod 딥링크): calltts://call?number=...&text=...&repeat=2&delay=4&mode=speaker&rate=1.0
 *   → ACTION_VIEW 로 들어오면 값을 화면에 채우고 곧바로 발신·낭독 시퀀스를 시작한다.
 * 진입 경로 3 (텍스트 공유): 다른 앱에서 text/plain 공유(ACTION_SEND)
 *   → "번호|텍스트", "번호\n텍스트" 또는 calltts:// 링크 형식을 해석한다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var etNumber: EditText
    private lateinit var etText: EditText
    private lateinit var rgMode: RadioGroup
    private lateinit var rgRepeat: RadioGroup
    private lateinit var etDelay: EditText
    private lateinit var etRate: EditText
    private lateinit var btnPermissions: Button
    private lateinit var btnPreview: Button
    private lateinit var btnCall: Button
    private lateinit var btnStop: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView

    private var pendingAutoStart = false
    private var previewTts: TextToSpeech? = null
    private var previewTtsReady = false
    private val logLines = mutableListOf<String>()

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val status = intent.getStringExtra(CallTtsService.EXTRA_STATUS)
            if (status != null) {
                tvStatus.text = "상태: $status"
            }
            val message = intent.getStringExtra(CallTtsService.EXTRA_LOG_MESSAGE)
            if (message != null) {
                val level = intent.getStringExtra(CallTtsService.EXTRA_LOG_LEVEL) ?: CallTtsService.LEVEL_INFO
                appendLog(message, level)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etNumber = findViewById(R.id.etNumber)
        etText = findViewById(R.id.etText)
        rgMode = findViewById(R.id.rgMode)
        rgRepeat = findViewById(R.id.rgRepeat)
        etDelay = findViewById(R.id.etDelay)
        etRate = findViewById(R.id.etRate)
        btnPermissions = findViewById(R.id.btnPermissions)
        btnPreview = findViewById(R.id.btnPreview)
        btnCall = findViewById(R.id.btnCall)
        btnStop = findViewById(R.id.btnStop)
        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)

        tvLog.text = getString(R.string.log_placeholder)

        btnPermissions.setOnClickListener { onPermissionsClicked() }
        btnPreview.setOnClickListener { onPreviewClicked() }
        btnCall.setOnClickListener { startCallSequence() }
        btnStop.setOnClickListener { onStopClicked() }

        setupPreviewTts()

        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(CallTtsService.ACTION_LOG),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(statusReceiver)
        } catch (e: Exception) {
            // 이미 해제된 경우 무시
        }
        try {
            previewTts?.stop()
            previewTts?.shutdown()
        } catch (e: Exception) {
            // 무시
        }
        previewTts = null
        previewTtsReady = false
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // 진입 인텐트 처리 (딥링크 / 텍스트 공유)
    // ---------------------------------------------------------------------

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data
                if (data != null && data.scheme?.lowercase(Locale.ROOT) == CallParams.SCHEME) {
                    val auto = data.getQueryParameter("auto") != "0"
                    applyParams(CallParams.fromUri(data), autoStart = auto)
                } else {
                    appendLog("알 수 없는 링크입니다: $data", CallTtsService.LEVEL_WARN)
                }
            }
            Intent.ACTION_SEND -> {
                val type = intent.type ?: ""
                if (type.startsWith("text/")) {
                    val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                    handleSharedText(shared)
                } else {
                    appendLog("text/plain 형식의 공유만 지원합니다. (받은 형식: $type)", CallTtsService.LEVEL_WARN)
                }
            }
        }
    }

    private fun applyParams(p: CallParams, autoStart: Boolean) {
        if (p.number.isNotEmpty()) etNumber.setText(p.number)
        if (p.text.isNotEmpty()) etText.setText(p.text)
        rgRepeat.check(if (p.repeatCount <= 1) R.id.rbRepeat1 else R.id.rbRepeat2)
        rgMode.check(if (p.mode == CallTtsService.MODE_CABLE) R.id.rbCable else R.id.rbSpeaker)
        etDelay.setText(p.delaySeconds.toString())
        etRate.setText(formatRate(p.rate))

        appendLog(
            "DroidPod 전달값 적용: 번호=${p.number.ifEmpty { "(없음)" }}, 텍스트 ${p.text.length}자, " +
                "${p.repeatCount}회, 대기 ${p.delaySeconds}초, 모드=${modeLabel(p.mode)}, 속도 ${formatRate(p.rate)}x",
            CallTtsService.LEVEL_OK
        )

        if (p.number.isEmpty()) {
            appendLog("전달된 링크에 전화번호(number)가 없습니다.", CallTtsService.LEVEL_ERROR)
            return
        }
        if (p.text.isEmpty()) {
            appendLog("전달된 링크에 텍스트(text)가 없습니다.", CallTtsService.LEVEL_ERROR)
            return
        }
        if (autoStart) {
            startCallSequence()
        } else {
            appendLog("auto=0 이므로 자동 발신하지 않았습니다. 실행 버튼을 누르면 전화를 겁니다.", CallTtsService.LEVEL_INFO)
        }
    }

    private fun handleSharedText(shared: String) {
        val trimmed = shared.trim()
        if (trimmed.isEmpty()) {
            appendLog("공유된 텍스트가 비어 있습니다.", CallTtsService.LEVEL_WARN)
            return
        }
        if (trimmed.startsWith("calltts://", ignoreCase = true)) {
            val uri = Uri.parse(trimmed)
            val auto = uri.getQueryParameter("auto") != "0"
            applyParams(CallParams.fromUri(uri), autoStart = auto)
            return
        }
        // "번호|텍스트" 또는 "번호\n텍스트" 형식이면 분리한다.
        val separators = listOf('|', '\n')
        for (sep in separators) {
            val idx = trimmed.indexOf(sep)
            if (idx > 0) {
                val head = trimmed.substring(0, idx)
                val tail = trimmed.substring(idx + 1).trim()
                if (looksLikePhoneNumber(head) && tail.isNotEmpty()) {
                    etNumber.setText(CallParams.normalizeNumber(head))
                    etText.setText(tail)
                    appendLog(
                        "공유 텍스트에서 번호와 본문을 분리했습니다. 실행 버튼을 누르면 전화를 겁니다.",
                        CallTtsService.LEVEL_OK
                    )
                    return
                }
            }
        }
        etText.setText(trimmed)
        appendLog(
            "공유 텍스트를 본문 칸에 넣었습니다. 전화번호를 입력한 뒤 실행 버튼을 눌러 주세요.",
            CallTtsService.LEVEL_INFO
        )
    }

    private fun looksLikePhoneNumber(raw: String): Boolean {
        val s = raw.trim()
        if (s.isEmpty() || s.length > 20) return false
        var digits = 0
        for (c in s) {
            when {
                c.isDigit() -> digits++
                c == '+' || c == '-' || c == ' ' || c == '(' || c == ')' -> Unit
                else -> return false
            }
        }
        return digits >= 7
    }

    // ---------------------------------------------------------------------
    // 권한
    // ---------------------------------------------------------------------

    private fun missingPermissions(): List<String> {
        val needed = mutableListOf(
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.ANSWER_PHONE_CALLS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun onPermissionsClicked() {
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            appendLog("필요한 권한이 이미 모두 허용되어 있습니다.", CallTtsService.LEVEL_OK)
            return
        }
        appendLog("권한 요청: ${missing.joinToString { it.substringAfterLast('.') }}", CallTtsService.LEVEL_INFO)
        ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return

        val missing = missingPermissions()
        if (missing.isEmpty()) {
            appendLog("권한이 모두 허용되었습니다.", CallTtsService.LEVEL_OK)
        } else {
            appendLog(
                "일부 권한이 거부되었습니다: ${missing.joinToString { it.substringAfterLast('.') }}. " +
                    "설정 > 애플리케이션 > DroidPod 전화 TTS > 권한에서 직접 허용해 주세요.",
                CallTtsService.LEVEL_WARN
            )
        }

        if (pendingAutoStart) {
            pendingAutoStart = false
            if (missing.isEmpty()) {
                startCallSequence()
            } else {
                appendLog("자동 시작을 취소했습니다. 권한을 허용한 뒤 실행 버튼을 눌러 주세요.", CallTtsService.LEVEL_WARN)
            }
        }
    }

    // ---------------------------------------------------------------------
    // 발신 + TTS 시퀀스 시작 / 중지
    // ---------------------------------------------------------------------

    private fun startCallSequence() {
        val number = CallParams.normalizeNumber(etNumber.text.toString())
        if (number.isEmpty()) {
            appendLog("전화번호를 입력해 주세요.", CallTtsService.LEVEL_ERROR)
            return
        }
        val text = etText.text.toString().trim()
        if (text.isEmpty()) {
            appendLog("읽어 줄 텍스트를 입력해 주세요.", CallTtsService.LEVEL_ERROR)
            return
        }

        val delaySec = CallParams.clampDelay(etDelay.text.toString().trim().toIntOrNull())
        val rate = CallParams.clampRate(etRate.text.toString().trim().toFloatOrNull())
        val repeat = if (rgRepeat.checkedRadioButtonId == R.id.rbRepeat1) 1 else 2
        val mode = if (rgMode.checkedRadioButtonId == R.id.rbCable) {
            CallTtsService.MODE_CABLE
        } else {
            CallTtsService.MODE_SPEAKER
        }

        val missing = missingPermissions()
        if (missing.isNotEmpty()) {
            pendingAutoStart = true
            appendLog(
                "권한이 필요합니다(${missing.joinToString { it.substringAfterLast('.') }}). 안내 창에서 모두 허용해 주세요.",
                CallTtsService.LEVEL_WARN
            )
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
            return
        }

        etNumber.setText(number)
        etDelay.setText(delaySec.toString())
        etRate.setText(formatRate(rate))

        appendLog(
            "전화 걸기 시작: $number / ${modeLabel(mode)} / ${repeat}회 / 대기 ${delaySec}초 / 속도 ${formatRate(rate)}x",
            CallTtsService.LEVEL_OK
        )
        tvStatus.text = "상태: 시작 요청"

        val params = CallParams(
            number = number,
            text = text,
            repeatCount = repeat,
            delaySeconds = delaySec,
            mode = mode,
            rate = rate
        )
        val serviceIntent = CallTtsService.createStartIntent(this, params)
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun onStopClicked() {
        try {
            previewTts?.stop()
        } catch (e: Exception) {
            // 무시
        }
        val stopped = stopService(Intent(this, CallTtsService::class.java))
        if (stopped) {
            appendLog("중지 요청을 보냈습니다.", CallTtsService.LEVEL_WARN)
        } else {
            appendLog("실행 중인 발신 작업이 없습니다.", CallTtsService.LEVEL_INFO)
        }
        tvStatus.text = "상태: 대기"
    }

    // ---------------------------------------------------------------------
    // 미리 듣기 (앱 안에서 TTS만 재생)
    // ---------------------------------------------------------------------

    private fun setupPreviewTts() {
        previewTts = TextToSpeech(applicationContext, object : TextToSpeech.OnInitListener {
            override fun onInit(status: Int) {
                runOnUiThread {
                    if (status == TextToSpeech.SUCCESS) {
                        val tts = previewTts
                        if (tts != null) {
                            try {
                                val lang = tts.setLanguage(Locale.KOREAN)
                                previewTtsReady = lang != TextToSpeech.LANG_MISSING_DATA &&
                                    lang != TextToSpeech.LANG_NOT_SUPPORTED
                            } catch (e: Exception) {
                                previewTtsReady = false
                            }
                            if (!previewTtsReady) {
                                appendLog(
                                    "한국어 TTS 데이터가 없습니다. 설정 > 일반(유틸리티) > 텍스트 읽어주기 > TTS 엔진에서 한국어를 설치해 주세요.",
                                    CallTtsService.LEVEL_WARN
                                )
                            }
                            try {
                                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                                    override fun onStart(utteranceId: String?) {
                                        // 미리 듣기 시작
                                    }

                                    override fun onDone(utteranceId: String?) {
                                        runOnUiThread {
                                            appendLog("미리 듣기 완료", CallTtsService.LEVEL_INFO)
                                        }
                                    }

                                    @Deprecated("Deprecated in Java")
                                    override fun onError(utteranceId: String?) {
                                        runOnUiThread {
                                            appendLog("미리 듣기 재생 오류", CallTtsService.LEVEL_ERROR)
                                        }
                                    }
                                })
                            } catch (e: Exception) {
                                // 무시
                            }
                        }
                    } else {
                        previewTtsReady = false
                        appendLog("미리 듣기용 TTS 초기화에 실패했습니다.", CallTtsService.LEVEL_WARN)
                    }
                }
            }
        })
    }

    private fun onPreviewClicked() {
        val text = etText.text.toString().trim()
        if (text.isEmpty()) {
            appendLog("미리 들을 텍스트를 입력해 주세요.", CallTtsService.LEVEL_ERROR)
            return
        }
        val tts = previewTts
        if (tts == null || !previewTtsReady) {
            appendLog(
                "TTS가 아직 준비되지 않았습니다. 잠시 후 다시 시도하거나 한국어 TTS 데이터를 설치해 주세요.",
                CallTtsService.LEVEL_WARN
            )
            return
        }
        val rate = CallParams.clampRate(etRate.text.toString().trim().toFloatOrNull())
        try {
            tts.setSpeechRate(rate)
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            appendLog("미리 듣기 재생 (속도 ${formatRate(rate)}x)", CallTtsService.LEVEL_INFO)
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "preview-" + System.currentTimeMillis())
        } catch (e: Exception) {
            appendLog("미리 듣기 재생 실패: ${e.javaClass.simpleName}", CallTtsService.LEVEL_ERROR)
        }
    }

    // ---------------------------------------------------------------------
    // 로그 / 유틸
    // ---------------------------------------------------------------------

    private fun appendLog(message: String, level: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
        val prefix = when (level) {
            CallTtsService.LEVEL_ERROR -> "[오류] "
            CallTtsService.LEVEL_WARN -> "[주의] "
            CallTtsService.LEVEL_OK -> "[완료] "
            else -> ""
        }
        logLines.add("$time $prefix$message")
        while (logLines.size > 200) {
            logLines.removeAt(0)
        }
        tvLog.text = logLines.joinToString("\n")
    }

    private fun formatRate(rate: Float): String = String.format(Locale.US, "%.1f", rate)

    private fun modeLabel(mode: String): String =
        if (mode == CallTtsService.MODE_CABLE) "3.5mm 케이블" else "스피커폰"

    companion object {
        private const val REQ_PERMISSIONS = 1001
    }
}
