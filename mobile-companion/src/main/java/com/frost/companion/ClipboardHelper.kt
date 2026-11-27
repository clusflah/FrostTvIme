package com.frost.companion

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context

data class ClipSendPayload(
    val text: String,
    val isExtractedOtp: Boolean
)

object ClipboardHelper {

    private val OTP_CONTEXT_REGEX = Regex(
        "验证码|校验码|动态码|确认码|安全码|登录码|登录代码|verification|passcode|one-time|security code",
        RegexOption.IGNORE_CASE
    )
    private val OTP_DIGITS_REGEX = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")

    fun readRaw(context: Context): String? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        if (!cm.hasPrimaryClip()) return null
        val desc = cm.primaryClipDescription
        if (desc != null &&
            !desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) &&
            !desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
        ) {
            // 部分密码管理器使用自定义 MIME，仍尝试读取首项文本
        }
        val item = cm.primaryClip?.getItemAt(0) ?: return null
        val raw = item.coerceToText(context)?.toString() ?: return null
        val cleaned = raw.replace("\r", "").trim('\n')
        return cleaned.ifEmpty { null }
    }

    fun readForQuickSend(context: Context): ClipSendPayload? {
        val raw = readRaw(context) ?: return null
        val otp = tryExtractOtp(raw)
        return if (otp != null) {
            ClipSendPayload(text = otp, isExtractedOtp = true)
        } else {
            ClipSendPayload(text = raw, isExtractedOtp = false)
        }
    }

    private fun tryExtractOtp(raw: String): String? {
        if (raw.length !in 8..300) return null
        if (raw.contains("://") || raw.contains("=") || raw.contains(";")) return null
        if (!OTP_CONTEXT_REGEX.containsMatchIn(raw)) return null
        return OTP_DIGITS_REGEX.find(raw)?.groupValues?.get(1)
    }
}
