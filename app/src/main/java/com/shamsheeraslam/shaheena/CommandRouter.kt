package com.shamsheeraslam.shaheena

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import java.net.URLEncoder
import java.util.Locale

sealed class CmdResult {
    data class Done(val message: String) : CmdResult()
    data class Confirm(val question: String, val run: () -> String) : CmdResult()
    object None : CmdResult()
}

/**
 * Maps spoken/typed commands (Urdu, Hindi, English) to safe Android actions.
 * Anything that contacts another person (call, SMS, WhatsApp) only prepares a draft
 * after the user confirms; the user presses the final send/call button themselves.
 */
class CommandRouter(private val ctx: Context) {

    private val openWords = listOf(
        "open", "kholo", "khol", "chalao", "start", "launch",
        "کھولو", "کھول", "چلاؤ", "چلا", "खोलो", "खोल", "चलाओ", "चला", "शुरू"
    )
    private val playWords = listOf(
        "play", "search", "lagao", "laga", "dikhao", "dekho", "suna",
        "سرچ", "لگاؤ", "لگا", "دکھاؤ", "دیکھو", "سنا", "सर्च", "लगाओ", "लगा", "दिखाओ", "देखो", "सुना"
    )
    private val noise = setOf(
        "open", "kholo", "khol", "chalao", "start", "launch", "play", "search", "lagao", "laga",
        "dikhao", "dekho", "suna", "par", "pe", "per", "me", "mein", "ka", "ki", "ko", "se", "to", "the", "on", "in", "for",
        "message", "msg", "bhejo", "bhej", "likho", "karo", "kar", "do", "de", "please",
        "کھولو", "کھول", "چلاؤ", "چلا", "سرچ", "لگاؤ", "لگا", "دکھاؤ", "دیکھو", "سنا", "پر", "میں", "کا", "کی", "کو", "سے",
        "پیغام", "میسج", "بھیجو", "بھیج", "لکھو", "کرو", "کر", "دو", "دے",
        "खोलो", "खोल", "चलाओ", "चला", "सर्च", "लगाओ", "लगा", "दिखाओ", "देखो", "सुना", "पर", "पे", "में", "का", "की", "को", "से",
        "मैसेज", "संदेश", "भेजो", "भेज", "लिखो", "करो", "कर", "दो", "दे",
        "youtube", "you", "tube", "یوٹیوب", "यूट्यूब", "यूटयूब",
        "whatsapp", "whats", "app", "واٹس", "ایپ", "واٹساپ", "व्हाट्सएप", "व्हाट्सऐप", "वाट्सएप", "व्हाट्सअप", "व्हॉट्सएप",
        "sms", "text", "ایس", "ایم", "एसएमएस",
        "call", "phone", "dial", "کال", "فون", "ڈائل", "कॉल", "फोन", "डायल",
        "maps", "map", "navigate", "directions", "نقشہ", "راستہ", "मैप", "रास्ता"
    )

    private val aliases = mapOf(
        "انسٹاگرام" to "instagram", "इंस्टाग्राम" to "instagram",
        "فیس بک" to "facebook", "फेसबुक" to "facebook",
        "کروم" to "chrome", "क्रोम" to "chrome",
        "گیلری" to "gallery", "गैलरी" to "gallery",
        "ٹیلیگرام" to "telegram", "टेलीग्राम" to "telegram",
        "جی میل" to "gmail", "जीमेल" to "gmail"
    )

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun launch(i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    private fun cleanQuery(t: String, extra: Set<String> = emptySet()): String =
        t.split(Regex("\\s+"))
            .filter { it.isNotBlank() && it !in noise && it !in extra }
            .joinToString(" ")
            .trim()

    private fun findNumber(t: String): Pair<String, String>? {
        val m = Regex("\\+?\\d[\\d\\s\\-]{7,14}\\d").find(t) ?: return null
        var d = m.value.filter { it.isDigit() }
        if (d.length == 10) d = "91$d"
        if (d.length < 11 || d.length > 14) return null
        return m.value to d
    }

    private fun fixHour(h: Int, t: String): Int {
        val pm = listOf("pm", "p.m", "شام", "رات", "دوپہر", "शाम", "रात", "दोपहर", "raat", "sham", "dopahar")
        return if (h < 12 && pm.any { t.contains(it) }) h + 12 else h
    }

    private fun parseTime(t: String): Pair<Int, Int>? {
        Regex("(\\d{1,2})\\s*[:.]\\s*(\\d{2})").find(t)?.let {
            val h = fixHour(it.groupValues[1].toInt(), t)
            val m = it.groupValues[2].toInt()
            if (h in 0..23 && m in 0..59) return h to m
        }
        Regex("(\\d{1,2})\\s*(?:baje|بجے|बजे|am|pm)").find(t)?.let {
            val h = fixHour(it.groupValues[1].toInt(), t)
            if (h in 0..23) return h to 0
        }
        return null
    }

    private val numWords = mapOf(
        "ایک" to 1, "دو" to 2, "تین" to 3, "چار" to 4, "پانچ" to 5, "چھ" to 6, "سات" to 7, "آٹھ" to 8, "نو" to 9, "دس" to 10, "گیارہ" to 11, "بارہ" to 12,
        "एक" to 1, "दो" to 2, "तीन" to 3, "चार" to 4, "पांच" to 5, "पाँच" to 5, "छह" to 6, "सात" to 7, "आठ" to 8, "नौ" to 9, "दस" to 10, "ग्यारह" to 11, "बारह" to 12,
        "ek" to 1, "do" to 2, "teen" to 3, "char" to 4, "paanch" to 5, "panch" to 5, "chhe" to 6, "saat" to 7, "aath" to 8, "nau" to 9, "das" to 10, "gyarah" to 11, "barah" to 12
    )

    private fun prepNumbers(t: String): String {
        var s = t
        for ((w, n) in numWords) {
            s = s.replace(
                Regex("(?<!\\p{L})" + Regex.escape(w) + "(?=\\s*(?:بجے|منٹ|बजे|मिनट|minute|min|baje))"),
                n.toString()
            )
        }
        return s
    }

    private fun setTorch(on: Boolean): String {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "اس فون میں ٹارچ نہیں ملی۔"
            cm.setTorchMode(id, on)
            if (on) "ٹارچ چالو کر دی۔" else "ٹارچ بند کر دی۔"
        } catch (e: Exception) {
            "ٹارچ نہیں چل سکی۔"
        }
    }

    fun route(raw: String): CmdResult {
        var low = raw.lowercase(Locale.ROOT).trim()
        for ((k, v) in aliases) low = low.replace(k, v)
        val t = low
        fun has(vararg w: String) = w.any { t.contains(it) }
        val verb = (openWords + playWords).any { t.contains(it) }

        // Torch
        if (has("torch", "flashlight", "flash light", "ٹارچ", "टॉर्च", "टार्च", "فلیش لائٹ")) {
            val off = has(" off", "band", "بند", "बंद", "بجھا", "बुझा")
            return CmdResult.Done(setTorch(!off))
        }

        // Volume
        if (has("volume", "awaz", "آواز", "आवाज", "वॉल्यूम", "والیوم", "وولیوم")) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val up = has("badha", "بڑھا", "बढ़ा", "बढा", "tez", "تیز", "तेज", " up", "increase", "zyada", "زیادہ", "ज़्यादा", "ज्यादा")
            val down = has("kam", "کم", "कम", "down", "decrease", "ghata", "گھٹا", "घटा")
            val mute = has("mute", "میوٹ", "म्यूट", "خاموش")
            if (mute) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                return CmdResult.Done("آواز بند کر دی۔")
            }
            if (down) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                return CmdResult.Done("آواز کم کر دی۔")
            }
            if (up) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                return CmdResult.Done("آواز بڑھا دی۔")
            }
        }

        // Alarm
        if (has("alarm", "الارم", "अलार्म")) {
            val tm = parseTime(prepNumbers(t))
                ?: return CmdResult.Done("وقت بھی بتائیں، مثلاً: صبح 6 بجے کا الارم لگاؤ۔")
            launch(
                Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, tm.first)
                    .putExtra(AlarmClock.EXTRA_MINUTES, tm.second)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            )
            return CmdResult.Done("الارم %d:%02d کے لیے کھول دیا۔ محفوظ کرنے کے لیے گھڑی کی اسکرین پر تصدیق کریں۔".format(tm.first, tm.second))
        }

        // Timer
        if (has("timer", "ٹائمر", "टाइमर")) {
            val n = Regex("(\\d+)").find(prepNumbers(t))?.groupValues?.get(1)?.toIntOrNull()
                ?: return CmdResult.Done("وقت بھی بتائیں، مثلاً: 10 منٹ کا ٹائمر لگاؤ۔")
            val secs = if (has("second", "سیکنڈ", "सेकंड")) n else n * 60
            launch(
                Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            )
            return CmdResult.Done("ٹائمر کھول دیا۔")
        }

        // WhatsApp draft (user taps send)
        if (has("whatsapp", "whats app", "واٹس ایپ", "واٹساپ", "व्हाट्सएप", "व्हाट्सऐप", "वाट्सएप", "व्हाट्सअप", "व्हॉट्सएप")) {
            val num = findNumber(t)
            var rest = t
            num?.let { rest = rest.replace(it.first, " ") }
            val msg = cleanQuery(rest)
            if (msg.isNotBlank()) {
                val target = num?.second
                val q = "واٹس ایپ میں یہ پیغام تیار کروں؟\n\"$msg\"\n" +
                    (if (target != null) "نمبر: +$target\n" else "رابطہ آپ خود چنیں گے۔\n") +
                    "بھیجنے کا بٹن آپ خود دبائیں گے۔"
                return CmdResult.Confirm(q) {
                    val url = if (target != null) "https://wa.me/$target?text=${enc(msg)}"
                    else "https://api.whatsapp.com/send?text=${enc(msg)}"
                    launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    "واٹس ایپ میں پیغام تیار ہے۔ بھیجنے کے لیے بٹن دبائیں۔"
                }
            }
        }

        // Call (opens dialer; user presses call)
        if (has("call", "phone", "dial", "کال", "فون", "ڈائل", "कॉल", "फोन", "डायल")) {
            val num = findNumber(t)
            if (num != null) {
                return CmdResult.Confirm("ڈائلر میں +${num.second} کھولوں؟\nکال کا بٹن آپ خود دبائیں گے۔") {
                    launch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:+${num.second}")))
                    "ڈائلر کھول دیا۔"
                }
            }
        }

        // SMS draft (user taps send)
        if (has("sms", "ایس ایم ایس", "एसएमएस", "text message")) {
            val num = findNumber(t)
            if (num != null) {
                val body = cleanQuery(t.replace(num.first, " "))
                return CmdResult.Confirm("+${num.second} کے لیے SMS تیار کروں؟\n\"$body\"\nبھیجنے کا بٹن آپ خود دبائیں گے۔") {
                    launch(
                        Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:+${num.second}"))
                            .putExtra("sms_body", body)
                    )
                    "SMS تیار ہے۔"
                }
            }
        }

        // YouTube
        if (has("youtube", "you tube", "یوٹیوب", "यूट्यूब", "यूटयूब") && verb) {
            val q = cleanQuery(t)
            if (q.isBlank()) {
                val li = ctx.packageManager.getLaunchIntentForPackage("com.google.android.youtube")
                if (li != null) {
                    launch(li)
                } else {
                    launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com")))
                }
                return CmdResult.Done("یوٹیوب کھول دیا۔")
            }
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${enc(q)}")))
            return CmdResult.Done("یوٹیوب پر \"$q\" تلاش کر رہی ہوں۔")
        }

        // Camera
        if (has("camera", "کیمرہ", "کیمرا", "कैमरा") && verb) {
            launch(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            return CmdResult.Done("کیمرہ کھول دیا۔")
        }

        // Settings
        if (has("settings", "setting", "سیٹنگ", "सेटिंग", "wifi", "وائی فائی", "वाईफाई", "bluetooth", "بلوٹوتھ", "ब्लूटूथ") && verb) {
            val action = when {
                has("wifi", "وائی فائی", "वाईफाई") -> Settings.ACTION_WIFI_SETTINGS
                has("bluetooth", "بلوٹوتھ", "ब्लूटूथ") -> Settings.ACTION_BLUETOOTH_SETTINGS
                else -> Settings.ACTION_SETTINGS
            }
            launch(Intent(action))
            return CmdResult.Done("سیٹنگز کھول دیں۔")
        }

        // Maps
        if (has("maps", "map ", "نقشہ", "मैप", "navigate", "directions", "راستہ", "रास्ता") && (verb || has("navigate", "directions"))) {
            val q = cleanQuery(t)
            val uri = if (q.isBlank()) "geo:0,0" else "geo:0,0?q=${enc(q)}"
            launch(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
            return CmdResult.Done(if (q.isBlank()) "نقشہ کھول دیا۔" else "نقشے پر \"$q\" دکھا رہی ہوں۔")
        }

        // Open any installed app by name
        if (verb) {
            val pm = ctx.packageManager
            val apps = pm.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
            )
            val hit = apps
                .map { it to it.loadLabel(pm).toString().lowercase(Locale.ROOT) }
                .filter { it.second.length >= 3 && t.contains(it.second) }
                .maxByOrNull { it.second.length }
            if (hit != null) {
                val li = pm.getLaunchIntentForPackage(hit.first.activityInfo.packageName)
                if (li != null) {
                    launch(li)
                    return CmdResult.Done("${hit.first.loadLabel(pm)} کھول دیا۔")
                }
            }
        }

        return CmdResult.None
    }
}
