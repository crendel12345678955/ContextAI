package com.contextai.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var rvChat: RecyclerView
    private lateinit var etMessage: EditText
    private lateinit var btnSend: Button
    private lateinit var btnSpeak: Button
    private lateinit var btnToggleVoice: Button
    private lateinit var tvTitle: TextView

    private val messages = mutableListOf<ChatMessage>()
    private lateinit var adapter: ChatAdapter
    private var tts: TextToSpeech? = null
    private var isVoiceEnabled = true

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val prefs by lazy {
        getSharedPreferences("context_ai_prefs", Context.MODE_PRIVATE)
    }

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spokenText = matches?.firstOrNull()
            if (!spokenText.isNullOrBlank()) {
                sendMessage(spokenText)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rvChat = findViewById(R.id.rvChat)
        etMessage = findViewById(R.id.etMessage)
        btnSend = findViewById(R.id.btnSend)
        btnSpeak = findViewById(R.id.btnSpeak)
        btnToggleVoice = findViewById(R.id.btnToggleVoice)
        tvTitle = findViewById(R.id.tvTitle)

        tts = TextToSpeech(this, this)
        isVoiceEnabled = prefs.getBoolean("voice_enabled", true)
        updateVoiceButton()

        adapter = ChatAdapter(messages) { aiText ->
            if (tts?.isSpeaking == true) {
                tts?.stop()
            } else {
                speakOut(aiText)
            }
        }
        rvChat.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        rvChat.adapter = adapter

        addMessage(
            "Здравствуйте! Я ваш помощник Context AI. Нажмите большую зелёную кнопку «Сказать голосом» внизу и задайте любой вопрос.",
            isUser = false,
            speak = false
        )

        btnSend.setOnClickListener {
            val text = etMessage.text.toString().trim()
            if (text.isNotEmpty()) {
                etMessage.text.clear()
                sendMessage(text)
            }
        }

        btnSpeak.setOnClickListener {
            tts?.stop()
            startVoiceInput()
        }

        btnToggleVoice.setOnClickListener {
            isVoiceEnabled = !isVoiceEnabled
            prefs.edit().putBoolean("voice_enabled", isVoiceEnabled).apply()
            if (!isVoiceEnabled) {
                tts?.stop()
            }
            updateVoiceButton()
        }

        // Hidden settings: Long press on "Context AI" title
        tvTitle.setOnLongClickListener {
            showSettingsDialog()
            true
        }
    }

    private fun updateVoiceButton() {
        btnToggleVoice.text = if (isVoiceEnabled) "🔊 Звук ВКЛ" else "🔇 Звук ВЫКЛ"
    }

    private fun startVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Говорите, я вас слушаю...")
        }
        try {
            speechLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Голосовой ввод недоступен на этом телефоне", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendMessage(userText: String) {
        addMessage(userText, isUser = true, speak = false)

        val apiKey = prefs.getString("api_key", "")?.trim() ?: ""
        val apiUrl = prefs.getString("api_url", "https://api.anymodel.org/v1/chat/completions")?.trim()
            ?: "https://api.anymodel.org/v1/chat/completions"
        val model = prefs.getString("model", "gpt-4o-mini")?.trim() ?: "gpt-4o-mini"
        val systemPrompt = prefs.getString(
            "system_prompt",
            "Ты добрый, терпеливый и вежливый помощник для пожилого человека. Отвечай просто, понятно, без сложных терминов и не слишком длинно, чтобы было удобно читать и слушать."
        ) ?: ""

        if (apiKey.isEmpty()) {
            addMessage(
                "Ключ API ещё не настроен. Чтобы открыть настройки, удерживайте название «Context AI» наверху экрана.",
                isUser = false,
                speak = true
            )
            return
        }

        val loadingIndex = messages.size
        addMessage("Думаю над ответом...", isUser = false, speak = false)

        CoroutineScope(Dispatchers.IO).launch {
            val reply = fetchAiResponse(apiUrl, apiKey, model, systemPrompt)
            withContext(Dispatchers.Main) {
                if (loadingIndex < messages.size) {
                    messages[loadingIndex] = ChatMessage(reply, isUser = false)
                    adapter.notifyItemChanged(loadingIndex)
                    rvChat.scrollToPosition(messages.size - 1)
                } else {
                    addMessage(reply, isUser = false, speak = false)
                }
                if (isVoiceEnabled) {
                    speakOut(reply)
                }
            }
        }
    }

    private fun fetchAiResponse(
        apiUrl: String,
        apiKey: String,
        model: String,
        systemPrompt: String
    ): String {
        return try {
            val jsonMessages = JSONArray()
            if (systemPrompt.isNotBlank()) {
                jsonMessages.put(JSONObject().apply {
                    put("role", "system")
                    put("content", systemPrompt)
                })
            }

            // Send last 10 messages for context (excluding greeting/loading)
            val recent = messages.dropLast(1).takeLast(10)
            for (msg in recent) {
                jsonMessages.put(JSONObject().apply {
                    put("role", if (msg.isUser) "user" else "assistant")
                    put("content", msg.text)
                })
            }

            val bodyJson = JSONObject().apply {
                put("model", model)
                put("messages", jsonMessages)
            }

            val requestBody = bodyJson.toString()
                .toRequestBody("application/json; charset=utf-8".toMediaType())

            val request = Request.Builder()
                .url(apiUrl)
                .addHeader("Authorization", "Bearer $apiKey")
                .addHeader("Content-Type", "application/json")
                .post(requestBody)
                .build()

            httpClient.newCall(request).execute().use { response ->
                val responseText = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return "Не удалось получить ответ (ошибка ${response.code}). Проверьте настройки API."
                }
                val json = JSONObject(responseText)
                val choices = json.optJSONArray("choices")
                val content = choices?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                content?.trim()?.ifEmpty { "Пустой ответ от сервера." }
                    ?: "Не удалось прочитать ответ от сервера."
            }
        } catch (e: Exception) {
            "Нет связи с интернетом или сервером. Попробуйте ещё раз чуть позже."
        }
    }

    private fun addMessage(text: String, isUser: Boolean, speak: Boolean) {
        messages.add(ChatMessage(text, isUser))
        adapter.notifyItemInserted(messages.size - 1)
        rvChat.scrollToPosition(messages.size - 1)
        if (!isUser && speak && isVoiceEnabled) {
            speakOut(text)
        }
    }

    private fun speakOut(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "context_ai_tts")
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ru", "RU")
            tts?.setSpeechRate(0.92f) // Slightly slower and clearer for elderly users
        }
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etApiUrl = view.findViewById<EditText>(R.id.etApiUrl)
        val etApiKey = view.findViewById<EditText>(R.id.etApiKey)
        val etModel = view.findViewById<EditText>(R.id.etModel)
        val etSystemPrompt = view.findViewById<EditText>(R.id.etSystemPrompt)

        etApiUrl.setText(prefs.getString("api_url", "https://api.anymodel.org/v1/chat/completions"))
        etApiKey.setText(prefs.getString("api_key", ""))
        etModel.setText(prefs.getString("model", "gpt-4o-mini"))
        etSystemPrompt.setText(
            prefs.getString(
                "system_prompt",
                "Ты добрый, терпеливый и вежливый помощник для пожилого человека. Отвечай просто, понятно, без сложных терминов и не слишком длинно, чтобы было удобно читать и слушать."
            )
        )

        AlertDialog.Builder(this)
            .setTitle("Настройки Context AI")
            .setView(view)
            .setPositiveButton("Сохранить") { _, _ ->
                prefs.edit()
                    .putString("api_url", etApiUrl.text.toString().trim())
                    .putString("api_key", etApiKey.text.toString().trim())
                    .putString("model", etModel.text.toString().trim())
                    .putString("system_prompt", etSystemPrompt.text.toString().trim())
                    .apply()
                Toast.makeText(this, "Настройки сохранены", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Очистить чат") { _, _ ->
                messages.clear()
                adapter.notifyDataSetChanged()
                addMessage(
                    "Чат очищен. Нажмите кнопку «Сказать голосом», чтобы задать новый вопрос.",
                    isUser = false,
                    speak = false
                )
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}
