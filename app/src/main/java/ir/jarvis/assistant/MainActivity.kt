package ir.jarvis.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

private data class ChatMessage(val sender: String, val text: String)

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var onText: ((String) -> Unit)? = null
    private var onStatus: ((String) -> Unit)? = null

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startListening()
        else speak("برای شنیدن صدای شما، اجازه میکروفون لازم است.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        }

        setContent {
            var status by remember { mutableStateOf("آماده‌ام؛ بنویسید یا صحبت کنید.") }
            var input by remember { mutableStateOf("") }
            var connectionCode by remember { mutableStateOf("") }
            var busy by remember { mutableStateOf(false) }
            var speakReplies by remember { mutableStateOf(true) }
            val scope = rememberCoroutineScope()
            val messages = remember {
                mutableStateListOf(ChatMessage("جارویس", "سلام! کد اتصال سرور را وارد کن؛ بعد می‌توانی مثل ChatGPT با من گفتگو کنی."))
            }

            fun sendMessage(raw: String) {
                val text = raw.trim()
                if (text.isBlank() || busy) return
                messages.add(ChatMessage("شما", text))
                input = ""

                val localReply = localCommand(text)
                if (localReply != null) {
                    messages.add(ChatMessage("جارویس", localReply))
                    if (speakReplies) speak(localReply)
                    status = "فرمان محلی اجرا شد."
                    return
                }

                if (connectionCode.isBlank()) {
                    val warning = "اول کد اتصال سرور را در کادر بالای صفحه وارد کن."
                    messages.add(ChatMessage("جارویس", warning))
                    status = "کد اتصال وارد نشده است."
                    return
                }

                busy = true
                status = "جارویس در حال فکر کردن است…"
                scope.launch {
                    val history = messages.takeLast(12).map {
                        (if (it.sender == "شما") "user" else "assistant") to it.text
                    }
                    val result = withContext(Dispatchers.IO) { askJarvis(connectionCode.trim(), history) }
                    messages.add(ChatMessage("جارویس", result))
                    if (speakReplies) speak(result)
                    busy = false
                    status = "آماده‌ام."
                }
            }

            onText = { text -> sendMessage(text) }
            onStatus = { status = it }

            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("JARVIS", style = MaterialTheme.typography.headlineLarge)
                        Text("دستیار صوتی و متنی فارسی", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = connectionCode,
                            onValueChange = { connectionCode = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("کد اتصال سرور جارویس") },
                            placeholder = { Text("کد اتصال را وارد کنید") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = speakReplies, onCheckedChange = { speakReplies = it })
                            Text("خواندن پاسخ با صدا")
                        }
                        Text(status, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))

                        LazyColumn(
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(messages) { message ->
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(message.sender, style = MaterialTheme.typography.labelMedium)
                                        Spacer(Modifier.height(4.dp))
                                        Text(message.text)
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = input,
                                onValueChange = { input = it },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text("پیامت را بنویس…") },
                                maxLines = 3
                            )
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = { sendMessage(input) }, enabled = input.isNotBlank() && !busy) {
                                Text(if (busy) "…" else "ارسال")
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Button(
                            onClick = { requestAndListen() },
                            modifier = Modifier.fillMaxWidth().height(52.dp),
                            enabled = !busy
                        ) { Text("🎙️ صحبت با جارویس") }
                    }
                }
            }
        }
    }

    private fun askJarvis(clientCode: String, history: List<Pair<String, String>>): String {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL("https://jarvis-ai-api.mohammadmahdieghbal132.workers.dev/chat").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20000
                readTimeout = 60000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-Jarvis-Client", clientCode)
            }
            val messagesJson = JSONArray()
            history.forEach { (role, content) ->
                messagesJson.put(JSONObject().put("role", role).put("content", content))
            }
            val payload = JSONObject().put("messages", messagesJson)
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (code in 200..299) json?.optString("reply")?.takeIf { it.isNotBlank() }
                ?: "سرور پاسخ خالی فرستاد."
            else when (code) {
                401 -> "کد اتصال سرور اشتباه است."
                503 -> "کلید OpenAI هنوز در تنظیمات سرور ثبت نشده است."
                else -> "خطای ارتباط با سرور ($code): ${json?.optString("error") ?: "درخواست ناموفق بود."}"
            }
        } catch (e: Exception) {
            "اتصال به سرور برقرار نشد؛ اینترنت را بررسی کن. (${e.localizedMessage ?: "خطای ناشناخته"})"
        } finally {
            connection?.disconnect()
        }
    }

    private fun localCommand(raw: String): String? {
        val command = raw.trim().lowercase(Locale("fa", "IR"))
        return when {
            command.contains("تنظیمات") -> {
                startActivity(Intent(Settings.ACTION_SETTINGS))
                "در حال باز کردن تنظیمات گوشی."
            }
            command.contains("وای فای") || command.contains("وای‌فای") -> {
                startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                "صفحه تنظیمات وای‌فای را باز کردم."
            }
            command.contains("بلوتوث") -> {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                "صفحه تنظیمات بلوتوث را باز کردم."
            }
            else -> null
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale("fa", "IR"))
            tts?.setSpeechRate(0.92f)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                onStatus?.invoke("صدای فارسی در موتور گفتار گوشی موجود نیست؛ باید نصب شود.")
            }
        }
    }

    private fun requestAndListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startListening()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startListening() {
        val sr = recognizer ?: run {
            onStatus?.invoke("تشخیص گفتار روی این گوشی در دسترس نیست.")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "fa-IR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "فرمان خود را بگویید")
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { onStatus?.invoke("گوش می‌دهم…") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { onStatus?.invoke("در حال پردازش…") }
            override fun onError(error: Int) { onStatus?.invoke("صدا دریافت نشد؛ دوباره تلاش کنید. (کد $error)") }
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text.isNullOrBlank()) onStatus?.invoke("متوجه نشدم؛ دوباره بگویید.")
                else { onStatus?.invoke("فرمان دریافت شد."); onText?.invoke(text) }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        sr.startListening(intent)
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis_reply")
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
