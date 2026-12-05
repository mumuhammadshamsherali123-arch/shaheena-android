package com.shamsheeraslam.shaheena

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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

    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var tts: TextToSpeech
    private lateinit var router: CommandRouter
    private val history = JSONArray()
    private var speakOn = true
    private var ttsReady = false

    private val speechLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val text = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) handle(text)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        log = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        input = findViewById(R.id.input)
        router = CommandRouter(this)
        tts = TextToSpeech(this, this)

        findViewById<Button>(R.id.send).setOnClickListener { sendInput() }
        findViewById<Button>(R.id.micUr).setOnClickListener { listen("ur-PK") }
        findViewById<Button>(R.id.micHi).setOnClickListener { listen("hi-IN") }
        findViewById<Button>(R.id.speakToggle).setOnClickListener { b ->
            speakOn = !speakOn
            (b as Button).text = if (speakOn) "🔊" else "🔇"
            if (!speakOn) tts.stop()
        }
        input.setOnEditorActionListener { _, _, _ -> sendInput(); true }

        addMsg(
            "شاہینہ",
            "السلام علیکم! میں آپ کے حکم مانتی ہوں:\n" +
                "• ٹارچ چالو/بند\n• آواز بڑھاؤ/کم کرو/میوٹ\n• 6:30 بجے کا الارم، 10 منٹ کا ٹائمر\n" +
                "• یوٹیوب پر نعت لگاؤ\n• واٹس ایپ پر پیغام (آپ خود بھیجیں گے)\n• کال/SMS 98xxxxxxxx (آپ خود دبائیں گے)\n" +
                "• کیمرہ، سیٹنگز، وائی فائی، نقشہ، کوئی بھی ایپ کھولو\n" +
                "باقی ہر بات پر میں عام چیٹ کی طرح جواب دیتی ہوں۔"
        )
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        var r = tts.setLanguage(Locale("ur", "PK"))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            r = tts.setLanguage(Locale("hi", "IN"))
        }
        ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }

    private fun sendInput() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        input.setText("")
        handle(t)
    }

    private fun listen(lang: String) {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
        try {
            speechLauncher.launch(i)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "اس فون میں آواز پہچاننے کی سہولت نہیں ملی۔", Toast.LENGTH_LONG).show()
        }
    }

    private fun addMsg(who: String, text: String) {
        log.append((if (log.text.isEmpty()) "" else "\n\n") + who + ": " + text)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun speak(text: String) {
        if (!speakOn || !ttsReady) return
        val clean = text.replace(Regex("[*#`_>]"), "").take(1500)
        tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "shaheena")
    }

    private fun handle(text: String) {
        addMsg("آپ", text)
        val result = try {
            router.route(text)
        } catch (e: Exception) {
            CmdResult.Done("یہ کارروائی اس فون پر نہیں ہو سکی۔")
        }
        when (result) {
            is CmdResult.Done -> { addMsg("شاہینہ", result.message); speak(result.message) }
            is CmdResult.Confirm -> {
                AlertDialog.Builder(this)
                    .setMessage(result.question)
                    .setPositiveButton("ہاں") { _, _ ->
                        val m = try { result.run() } catch (e: Exception) { "یہ کارروائی نہیں ہو سکی۔" }
                        addMsg("شاہینہ", m); speak(m)
                    }
                    .setNegativeButton("نہیں") { _, _ -> addMsg("شاہینہ", "ٹھیک ہے، منسوخ کر دیا۔") }
                    .show()
            }
            is CmdResult.None -> askBackend(text)
        }
    }

    private fun askBackend(text: String) {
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
                addMsg("شاہینہ", reply)
                speak(reply)
            }
        }
    }
}
