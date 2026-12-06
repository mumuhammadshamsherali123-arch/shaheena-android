package com.shamsheeraslam.shaheena

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.ActivityNotFoundException
import android.content.res.ColorStateList
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val BACKEND = "https://shaheena-studio.onrender.com"
    }

    private enum class St { IDLE, LISTENING, THINKING, SPEAKING }

    private lateinit var ring: View
    private lateinit var avatar: ImageView
    private lateinit var tts: TextToSpeech
    private lateinit var router: CommandRouter
    private var recognizer: SpeechRecognizer? = null
    private var anim: ObjectAnimator? = null
    private val history = JSONArray()
    private var state = St.IDLE
    private var pending: (() -> String)? = null
    private var dialog: AlertDialog? = null
    private var afterSpeech: (() -> Unit)? = null
    private var ttsReady = false
    private var greeted = false
    private var wantHandsFree = false
    private var askedNotif = false
    private var askedOverlay = false
    private var askedBattery = false

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { toggleHandsFree() }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (wantHandsFree) { wantHandsFree = false; toggleHandsFree() } else startListening()
            } else say("مائیک کی اجازت کے بغیر میں سن نہیں سکتی۔")
        }

    private val fallbackLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val text = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) handleHeard(text) else setState(St.IDLE)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ring = findViewById(R.id.ring)
        avatar = findViewById(R.id.avatar)
        avatar.outlineProvider = ViewOutlineProvider.BACKGROUND
        avatar.clipToOutline = true
        router = CommandRouter(this)
        tts = TextToSpeech(this, this)
        findViewById<View>(R.id.root).setOnClickListener { onTap() }
        findViewById<View>(R.id.root).setOnLongClickListener { toggleHandsFree(); true }
        if (getSharedPreferences("shaheena", MODE_PRIVATE).getBoolean("handsfree", false) &&
            !ListenService.running &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                ContextCompat.startForegroundService(this, Intent(this, ListenService::class.java))
                startService(Intent(this, ListenService::class.java).setAction(ListenService.ACT_PAUSE))
            } catch (e: Exception) { /* ignore */ }
        }
        setState(St.IDLE)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val r = tts.setLanguage(Locale("ur", "PK"))
        ttsReady = true
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            Toast.makeText(this, "اردو آواز انسٹال کریں (Google Text-to-Speech)", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            } catch (e: Exception) { /* ignore */ }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { finished() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { finished() }
        })
        if (!greeted) {
            greeted = true
            say("السلام علیکم! مجھ پر ٹیپ کر کے حکم دیں۔")
        }
    }

    private fun finished() {
        runOnUiThread {
            setState(St.IDLE)
            val a = afterSpeech
            afterSpeech = null
            a?.invoke()
        }
    }

    override fun onDestroy() {
        anim?.cancel()
        recognizer?.destroy()
        tts.shutdown()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (ListenService.running) {
            startService(Intent(this, ListenService::class.java).setAction(ListenService.ACT_PAUSE))
        }
        val i = intent
        if (i != null && i.getBooleanExtra("autolisten", false)) {
            i.removeExtra("autolisten")
            avatar.postDelayed({
                if (ttsReady) say("جی؟") { startListening() } else startListening()
            }, 250)
        }
    }

    override fun onPause() {
        super.onPause()
        if (ListenService.running) {
            startService(Intent(this, ListenService::class.java).setAction(ListenService.ACT_RESUME))
        }
    }

    private fun hasPorcupineAsset(): Boolean =
        try { assets.open("hey_shaheena.ppn").close(); true } catch (e: Exception) { false }

    private fun askKey(onDone: () -> Unit) {
        val et = EditText(this)
        et.hint = "Picovoice AccessKey"
        et.setSingleLine()
        AlertDialog.Builder(this)
            .setTitle("Picovoice AccessKey")
            .setView(et)
            .setPositiveButton("محفوظ") { _, _ ->
                val k = et.text.toString().trim()
                val e = getSharedPreferences("shaheena", MODE_PRIVATE).edit()
                if (k.isNotEmpty()) e.putString("pv_key", k) else e.putBoolean("pv_skip", true)
                e.apply()
                onDone()
            }
            .setNegativeButton("چھوڑیں") { _, _ ->
                getSharedPreferences("shaheena", MODE_PRIVATE).edit().putBoolean("pv_skip", true).apply()
                onDone()
            }
            .show()
    }

    // ---------- Hands-free ("Hey Shaheena") ----------
    private fun toggleHandsFree() {
        if (ListenService.running) {
            startService(Intent(this, ListenService::class.java).setAction(ListenService.ACT_STOP))
            getSharedPreferences("shaheena", MODE_PRIVATE).edit().putBoolean("handsfree", false).apply()
            say("ہینڈز فری بند کر دیا۔")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            wantHandsFree = true
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && !askedNotif &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotif = true
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val prefs = getSharedPreferences("shaheena", MODE_PRIVATE)
        if (hasPorcupineAsset() && !prefs.contains("pv_key") && !prefs.getBoolean("pv_skip", false)) {
            askKey { toggleHandsFree() }
            return
        }
        if (!Settings.canDrawOverlays(this) && !askedOverlay) {
            askedOverlay = true
            say("اگلی اسکرین میں شاہینہ کو دوسری ایپس کے اوپر چلنے کی اجازت دیں، پھر واپس آ کر ایپ کو دیر تک دبائیں۔")
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) { /* ignore */ }
            return
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !askedBattery) {
            askedBattery = true
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (e: Exception) { /* ignore */ }
        }
        ContextCompat.startForegroundService(this, Intent(this, ListenService::class.java))
        startService(Intent(this, ListenService::class.java).setAction(ListenService.ACT_PAUSE))
        getSharedPreferences("shaheena", MODE_PRIVATE).edit().putBoolean("handsfree", true).apply()
        say("ہینڈز فری چالو ہو گیا۔ ایپ سے باہر جا کر کہیں: ہے شاہینہ۔")
    }

    // ---------- UI state ----------
    private fun pulse(from: Float, to: Float, ms: Long) {
        anim?.cancel()
        anim = ObjectAnimator.ofPropertyValuesHolder(
            ring,
            PropertyValuesHolder.ofFloat("scaleX", from, to),
            PropertyValuesHolder.ofFloat("scaleY", from, to)
        ).apply {
            duration = ms
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun setState(s: St) {
        state = s
        when (s) {
            St.IDLE -> {
                ring.backgroundTintList = ColorStateList.valueOf(0x44A968C6)
                pulse(1.0f, 1.04f, 1800)
            }
            St.LISTENING -> {
                anim?.cancel()
                ring.backgroundTintList = ColorStateList.valueOf(0x8800E5A0.toInt())
                ring.scaleX = 1f; ring.scaleY = 1f
            }
            St.THINKING -> {
                ring.backgroundTintList = ColorStateList.valueOf(0x88FFC107.toInt())
                pulse(1.0f, 1.08f, 500)
            }
            St.SPEAKING -> {
                ring.backgroundTintList = ColorStateList.valueOf(0x88F43F5E.toInt())
                pulse(1.0f, 1.07f, 700)
            }
        }
    }

    // ---------- Interaction ----------
    private fun onTap() {
        when (state) {
            St.SPEAKING -> {
                afterSpeech = null
                tts.stop()
                startListening()
            }
            St.LISTENING -> recognizer?.stopListening()
            St.THINKING -> {}
            St.IDLE -> startListening()
        }
    }

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            try {
                setState(St.LISTENING)
                fallbackLauncher.launch(intent)
            } catch (e: ActivityNotFoundException) {
                setState(St.IDLE)
                say("اس فون میں آواز پہچاننے کی سہولت نہیں ملی۔")
            }
            return
        }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                val k = 1f + rmsdB.coerceIn(0f, 10f) / 30f
                ring.scaleX = k; ring.scaleY = k
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                ring.scaleX = 1f; ring.scaleY = 1f
            }
            override fun onError(error: Int) {
                setState(St.IDLE)
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH -> say("سمجھ نہیں آیا، دوبارہ ٹیپ کریں۔")
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {}
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        say("انٹرنیٹ نہیں چل رہا۔")
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        permLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    else -> say("آواز نہیں سنی جا سکی، دوبارہ ٹیپ کریں۔")
                }
            }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text.isNullOrBlank()) setState(St.IDLE) else handleHeard(text)
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        setState(St.LISTENING)
        r.startListening(intent)
    }

    private fun isNo(s: String) = listOf("نہیں", "نا ", "منسوخ", "نہ ", "no", "nahi", "cancel", "नहीं", "मत", "रद्द").any { s.contains(it) }
    private fun isYes(s: String) = listOf("ہاں", "جی", "ٹھیک", "کر دو", "کرو", "yes", "haan", "han", "ok", "हाँ", "हां", "जी", "ठीक", "कर दो").any { s.contains(it) }

    private fun handleHeard(text: String) {
        val p = pending
        if (p != null) {
            val low = text.lowercase(Locale.ROOT)
            pending = null
            dialog?.dismiss()
            if (!isNo(low) && isYes(low)) {
                val m = try { p() } catch (e: Exception) { "یہ کارروائی نہیں ہو سکی۔" }
                say(m)
            } else {
                say("ٹھیک ہے، منسوخ کر دیا۔")
            }
            return
        }
        val res = try {
            router.route(text)
        } catch (e: Exception) {
            CmdResult.Done("یہ کارروائی اس فون پر نہیں ہو سکی۔")
        }
        when (res) {
            is CmdResult.Done -> say(res.message)
            is CmdResult.Confirm -> askConfirm(res)
            is CmdResult.None -> askBackend(text)
        }
    }

    private fun askConfirm(res: CmdResult.Confirm) {
        pending = res.run
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setMessage(res.question)
            .setPositiveButton("ہاں") { _, _ ->
                val p = pending
                pending = null
                recognizer?.cancel()
                tts.stop()
                afterSpeech = null
                if (p != null) {
                    val m = try { p() } catch (e: Exception) { "یہ کارروائی نہیں ہو سکی۔" }
                    say(m)
                }
            }
            .setNegativeButton("نہیں") { _, _ ->
                pending = null
                recognizer?.cancel()
                tts.stop()
                afterSpeech = null
                say("ٹھیک ہے، منسوخ کر دیا۔")
            }
            .setOnCancelListener { pending = null }
            .show()
        say(res.question + " ہاں یا نہیں بولیں۔") { if (pending != null) startListening() }
    }

    private fun say(text: String, after: (() -> Unit)? = null) {
        if (!ttsReady) {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            setState(St.IDLE)
            return
        }
        afterSpeech = after
        setState(St.SPEAKING)
        val clean = text.replace(Regex("[*#`_>]"), "").take(1500)
        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime())
    }

    private fun askBackend(text: String) {
        setState(St.THINKING)
        thread {
            val reply = try {
                val body = JSONObject()
                    .put("message", text)
                    .put("language", "ur")
                    .put("history", JSONArray(history.toString()))
                val c = URL("$BACKEND/api/chat").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 20000
                c.readTimeout = 90000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val stream = if (c.responseCode in 200..299) c.inputStream else c.errorStream
                val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                JSONObject(raw).optString("reply").ifBlank { "جواب نہیں ملا۔" }
            } catch (e: Exception) {
                "سرور سے رابطہ نہیں ہو سکا۔ انٹرنیٹ دیکھیں؛ پہلی بار ایک منٹ لگ سکتا ہے۔"
            }
            runOnUiThread {
                history.put(JSONObject().put("role", "user").put("text", text))
                history.put(JSONObject().put("role", "assistant").put("text", reply))
                while (history.length() > 12) history.remove(0)
                say(reply)
            }
        }
    }
}
