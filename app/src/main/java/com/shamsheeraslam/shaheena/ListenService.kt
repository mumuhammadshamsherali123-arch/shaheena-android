package com.shamsheeraslam.shaheena

import ai.picovoice.porcupine.PorcupineManager
import ai.picovoice.porcupine.PorcupineManagerCallback
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Hands-free mode: keeps listening in the background and reacts when it hears
 * "Hey Shaheena" (شاہینہ / शाहीना). Shows a permanent notification while active.
 */
class ListenService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val CH = "shaheena_listen"
        const val ACT_STOP = "com.shamsheeraslam.shaheena.STOP"
        const val ACT_PAUSE = "com.shamsheeraslam.shaheena.PAUSE"
        const val ACT_RESUME = "com.shamsheeraslam.shaheena.RESUME"
        @Volatile var running = false
    }

    private enum class Mode { WAKE, COMMAND, CONFIRM }

    private val main = Handler(Looper.getMainLooper())
    private var rec: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var router: CommandRouter? = null
    private var mode = Mode.WAKE
    private var pending: (() -> String)? = null
    private var busy = false
    private var paused = false
    private var stopped = false
    private val history = JSONArray()
    private var pm: PorcupineManager? = null
    private var usePorcupine = false

    private val restartRunnable = Runnable { listen() }
    private val modeTimeout = Runnable { mode = Mode.WAKE; pending = null }

    // Strict wake names: the short forms (شاہین / शाहीन / shaheen = "falcon", a common word) are NOT used.
    private val wakeNames = setOf(
        "شاہینہ", "شاہینا", "شاہینه", "شاہینے", "شاھینہ", "شہینہ",
        "शाहीना", "शाहिना", "शहीना", "शाहेना",
        "shaheena", "shahina", "shahena", "shaheenaa"
    )
    private val wakePrefixes = setOf(
        "hey", "hay", "hi", "hello", "ہے", "ہیے", "ہی", "ہیلو", "ہائے", "اے",
        "हे", "हेय", "हेलो", "हाय", "ऐ", "ए", "ओ"
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACT_PAUSE -> {
                paused = true
                main.removeCallbacks(restartRunnable)
                rec?.cancel()
                stopPorcupine()
                return START_STICKY
            }
            ACT_RESUME -> {
                paused = false
                restart(300)
                return START_STICKY
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.createNotificationChannel(
                    NotificationChannel(CH, "شاہینہ ہینڈز فری", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            router = CommandRouter(this)
            tts = TextToSpeech(this, this)
            initPorcupine()
            restart(500)
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, ListenService::class.java).setAction(ACT_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("شاہینہ سن رہی ہے")
            .setContentText("کہیں: ہے شاہینہ")
            .setContentIntent(open)
            .addAction(0, "بند کریں", stop)
            .setOngoing(true)
            .build()
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val t = tts ?: return
        t.setLanguage(Locale("ur", "PK"))
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post { busy = false; restart(300) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post { busy = false; restart(300) } }
        })
        ttsReady = true
    }

    override fun onDestroy() {
        running = false
        stopped = true
        main.removeCallbacksAndMessages(null)
        rec?.destroy()
        try { pm?.stop(); pm?.delete() } catch (e: Exception) { /* ignore */ }
        tts?.shutdown()
        super.onDestroy()
    }

    // ---------- listening loop ----------
    private fun restart(delayMs: Long) {
        main.removeCallbacks(restartRunnable)
        main.postDelayed(restartRunnable, delayMs)
    }

    private fun listen() {
        if (stopped || busy || paused) return
        if (usePorcupine && mode == Mode.WAKE) { startPorcupine(); return }
        stopPorcupine()
        // Do not interrupt a movie/YouTube/music: the speech recognizer takes audio focus and would pause it.
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (am.isMusicActive) { restart(3000); return }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) { stopSelf(); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { stopSelf(); return }
        rec?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) { stopSelf(); return }
                val d = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) 1500L else 300L
                restart(d)
            }
            override fun onResults(results: Bundle?) {
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                if (list.isNullOrEmpty() || list.first().isBlank()) { restart(300); return }
                process(list)
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        r.startListening(i)
    }

    /**
     * Returns the words after the wake phrase, or null if the wake phrase was not said.
     * Accepted: "hey Shaheena ..." (a greeting word right before the name), or the name alone
     * as the whole utterance. A name inside a normal sentence is ignored.
     */
    private fun afterWake(text: String): String? {
        val tokens = text.lowercase(Locale.ROOT)
            .split(Regex("[\\s,،.۔!?]+"))
            .filter { it.isNotBlank() }
        val i = tokens.indexOfFirst { it in wakeNames }
        if (i < 0) return null
        val prefixOk = i > 0 && tokens[i - 1] in wakePrefixes
        val aloneOk = tokens.size == 1
        if (!prefixOk && !aloneOk) return null
        return tokens.drop(i + 1).joinToString(" ")
    }

    private fun enter(m: Mode) {
        mode = m
        main.removeCallbacks(modeTimeout)
        if (m != Mode.WAKE) main.postDelayed(modeTimeout, 15000)
    }

    private fun isNo(s: String) = listOf("نہیں", "منسوخ", "نہ ", "no", "nahi", "cancel", "नहीं", "मत", "रद्द").any { s.contains(it) }
    private fun isYes(s: String) = listOf("ہاں", "جی", "ٹھیک", "کر دو", "کرو", "yes", "haan", "han", "ok", "हाँ", "हां", "जी", "ठीक", "कर दो").any { s.contains(it) }

    private fun process(list: List<String>) {
        val text = list.first()
        when (mode) {
            Mode.WAKE -> {
                val hit = list.firstNotNullOfOrNull { afterWake(it) }
                if (hit == null) { restart(200); return }
                if (hit.isBlank()) {
                    bringToFront(true)
                } else {
                    execute(hit)
                }
            }
            Mode.COMMAND -> {
                enter(Mode.WAKE)
                val c = afterWake(text)?.takeIf { it.isNotBlank() } ?: text
                execute(c)
            }
            Mode.CONFIRM -> {
                val low = text.lowercase(Locale.ROOT)
                val p = pending
                pending = null
                enter(Mode.WAKE)
                if (p != null && !isNo(low) && isYes(low)) {
                    val m = try { p() } catch (e: Exception) { "یہ کارروائی نہیں ہو سکی۔" }
                    say(m)
                } else {
                    say("ٹھیک ہے، منسوخ کر دیا۔")
                }
            }
        }
    }

    private fun execute(cmd: String) {
        val res = try {
            router?.route(cmd) ?: CmdResult.None
        } catch (e: Exception) {
            CmdResult.Done("یہ کارروائی اس فون پر نہیں ہو سکی۔")
        }
        when (res) {
            is CmdResult.Done -> say(res.message)
            is CmdResult.Confirm -> {
                pending = res.run
                enter(Mode.CONFIRM)
                say(res.question + " ہاں یا نہیں بولیں۔")
            }
            is CmdResult.None -> { bringToFront(false); askBackend(cmd) }
        }
    }

    // ---------- optional offline wake-word engine (Picovoice Porcupine) ----------
    // Used only when the user saved an AccessKey and the app contains assets/hey_shaheena.ppn.
    private fun initPorcupine() {
        try {
            val key = getSharedPreferences("shaheena", MODE_PRIVATE).getString("pv_key", null)
            if (key.isNullOrBlank()) return
            val out = File(filesDir, "hey_shaheena.ppn")
            assets.open("hey_shaheena.ppn").use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            pm = PorcupineManager.Builder()
                .setAccessKey(key)
                .setKeywordPath(out.absolutePath)
                .setSensitivity(0.7f)
                .build(applicationContext, PorcupineManagerCallback { main.post { onWake() } })
            usePorcupine = true
        } catch (e: Exception) {
            usePorcupine = false
        }
    }

    private fun startPorcupine() {
        if (stopped || busy || paused) return
        try {
            pm?.start()
        } catch (e: Exception) {
            usePorcupine = false
            restart(300)
        }
    }

    private fun stopPorcupine() {
        if (!usePorcupine) return
        try { pm?.stop() } catch (e: Exception) { /* ignore */ }
    }

    private fun onWake() {
        if (paused || busy || stopped) return
        stopPorcupine()
        bringToFront(true)
    }

    /** Shows the Shaheena screen on top (needs "display over other apps"). */
    private fun bringToFront(autoListen: Boolean) {
        if (!Settings.canDrawOverlays(this)) {
            if (autoListen) {
                enter(Mode.COMMAND)
                say("جی؟")
            }
            return
        }
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra("autolisten", autoListen)
            )
        } catch (e: Exception) {
            if (autoListen) {
                enter(Mode.COMMAND)
                say("جی؟")
            }
        }
        restart(4000)
    }

    private fun say(text: String) {
        busy = true
        rec?.cancel()
        stopPorcupine()
        val t = tts
        if (!ttsReady || t == null) { busy = false; restart(300); return }
        t.speak(text.replace(Regex("[*#`_>]"), "").take(1500), TextToSpeech.QUEUE_FLUSH, null, "s" + System.nanoTime())
    }

    private fun askBackend(text: String) {
        busy = true
        rec?.cancel()
        stopPorcupine()
        thread {
            val reply = try {
                val body = JSONObject()
                    .put("message", text)
                    .put("language", "ur")
                    .put("history", JSONArray(history.toString()))
                val c = URL(MainActivity.BACKEND + "/api/chat").openConnection() as HttpURLConnection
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
                "سرور سے رابطہ نہیں ہو سکا۔"
            }
            main.post {
                history.put(JSONObject().put("role", "user").put("text", text))
                history.put(JSONObject().put("role", "assistant").put("text", reply))
                while (history.length() > 12) history.remove(0)
                say(reply)
            }
        }
    }
}
