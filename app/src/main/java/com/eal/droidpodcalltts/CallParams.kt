package com.eal.droidpodcalltts

import android.net.Uri
import java.util.Locale

/**
 * 전화 발신 + TTS 낭독에 필요한 값 묶음.
 *
 * 딥링크 예시:
 *   calltts://call?number=01012345678&text=안녕하세요&repeat=2&delay=4&mode=speaker&rate=1.0
 *
 * 인식하는 쿼리 파라미터:
 *   number (또는 to, phone)  : 전화번호 (필수). 하이픈·공백·괄호는 자동 제거
 *   text   (또는 message, body) : 읽어 줄 텍스트 (필수, URL 인코딩 필요)
 *   repeat (또는 count)      : 반복 횟수 1~2 (기본 2)
 *   delay  (또는 delaySec)   : 통화 연결 후 대기 초 0~30 (기본 4, 소수 가능)
 *   mode                     : speaker(기본) 또는 cable
 *   rate   (또는 speed)      : 말하기 속도 0.8~1.3 (기본 1.0)
 *   auto                     : 0이면 자동 발신하지 않고 화면에 값만 채움 (기본 1 = 자동 발신)
 */
data class CallParams(
    val number: String,
    val text: String,
    val repeatCount: Int = 2,
    val delaySeconds: Int = 4,
    val mode: String = "speaker",
    val rate: Float = 1.0f
) {
    companion object {
        const val SCHEME = "calltts"
        const val DEFAULT_REPEAT = 2
        const val DEFAULT_DELAY = 4
        const val DEFAULT_RATE = 1.0f
        const val MIN_REPEAT = 1
        const val MAX_REPEAT = 2
        const val MIN_DELAY = 0
        const val MAX_DELAY = 30
        const val MIN_RATE = 0.8f
        const val MAX_RATE = 1.3f

        /** 숫자와 맨 앞 '+'만 남깁니다. 하이픈·공백·괄호 등은 제거합니다. */
        fun normalizeNumber(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val sb = StringBuilder()
            for (i in trimmed.indices) {
                val c = trimmed[i]
                if (c.isDigit()) {
                    sb.append(c)
                } else if (c == '+' && sb.isEmpty() && i == 0) {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        fun clampRepeat(value: Int?): Int = (value ?: DEFAULT_REPEAT).coerceIn(MIN_REPEAT, MAX_REPEAT)

        fun clampDelay(value: Int?): Int = (value ?: DEFAULT_DELAY).coerceIn(MIN_DELAY, MAX_DELAY)

        fun clampRate(value: Float?): Float {
            val v = value ?: DEFAULT_RATE
            if (v.isNaN() || v.isInfinite()) return DEFAULT_RATE
            return v.coerceIn(MIN_RATE, MAX_RATE)
        }

        fun normalizeMode(raw: String?): String {
            val v = raw?.trim()?.lowercase(Locale.ROOT) ?: return CallTtsService.MODE_SPEAKER
            return when (v) {
                "cable", "wired", "headset", "jack", "3.5", "3.5mm", "cable_mode" -> CallTtsService.MODE_CABLE
                else -> CallTtsService.MODE_SPEAKER
            }
        }

        fun fromUri(uri: Uri): CallParams {
            val number = normalizeNumber(
                uri.getQueryParameter("number")
                    ?: uri.getQueryParameter("to")
                    ?: uri.getQueryParameter("phone")
                    ?: ""
            )
            val text = uri.getQueryParameter("text")
                ?: uri.getQueryParameter("message")
                ?: uri.getQueryParameter("body")
                ?: ""
            val repeat = clampRepeat(
                uri.getQueryParameter("repeat")?.trim()?.toIntOrNull()
                    ?: uri.getQueryParameter("count")?.trim()?.toIntOrNull()
            )
            val delay = clampDelay(
                uri.getQueryParameter("delay")?.trim()?.toDoubleOrNull()?.toInt()
                    ?: uri.getQueryParameter("delaySec")?.trim()?.toIntOrNull()
            )
            val mode = normalizeMode(uri.getQueryParameter("mode"))
            val rate = clampRate(
                (uri.getQueryParameter("rate") ?: uri.getQueryParameter("speed"))?.trim()?.toFloatOrNull()
            )
            return CallParams(
                number = number,
                text = text.trim(),
                repeatCount = repeat,
                delaySeconds = delay,
                mode = mode,
                rate = rate
            )
        }
    }
}
