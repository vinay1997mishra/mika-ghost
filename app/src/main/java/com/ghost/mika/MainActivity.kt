package com.ghost.mika

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
import java.util.UUID

/**
 * Mika setup screen. One-time setup:
 *  1. Enable Mika in Accessibility settings.
 *  2. Paste the Worker URL + Key that Ghost gives you.
 *  3. Start the bridge. Ghost can then drive this phone's apps.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS = "mika"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_WORKER_URL = "worker_url"
        const val KEY_KEY = "key"
        const val KEY_BRIDGE_ON = "bridge_on"
        const val KEY_LAST_TARGET = "last_target"
        /** Voice on/off (Mika speaks its replies aloud). */
        const val KEY_VOICE = "voice_on"
        /** Voice clone: path of his recorded voice sample (for cloning). */
        const val KEY_VOICE_SAMPLE = "voice_sample_path"

        /** Current MainActivity (if open) so the Bridge can show a Ghost
         *  reply bubble in the chat. */
        @Volatile
        var current: MainActivity? = null

        /** Voice input request code. */
        const val REQUEST_VOICE = 1001

        /** Show a Ghost reply bubble in Mika's chat (from any thread) —
         *  and SPEAK it aloud (Hindi or English, his voice if cloned). */
        fun showChatReply(text: String) {
            val act = current ?: return
            act.runOnUiThread {
                act.addChatMessage(text, mine = false)
                act.speak(text)
            }
        }

        /** Speak text aloud (from any thread). */
        fun speakOut(text: String) {
            val act = current ?: return
            act.runOnUiThread { act.speak(text) }
        }
    }

    // ---- VOICE: speak in normal Hindi AND English, in HIS voice ----
    // TextToSpeech with Hindi (hi-IN) + English (en-IN). Mika detects
    // the language of the text (Devanagari = Hindi, else English) and
    // speaks in that language. If his voice has been cloned (a voice
    // sample recorded and a clone built), the clone voice is used
    // instead of the system voice.
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
        }
    }

    /** Is the text Hindi (Devanagari) or English? */
    private fun isHindi(text: String): Boolean {
        return text.any { it in '\u0900'..'\u097F' }
    }

    fun speak(text: String) {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_VOICE, true)) return
        val t = tts ?: return
        if (!ttsReady) return
        val clean = text.trim()
        if (clean.isEmpty()) return
        // Hindi (Devanagari) -> hi-IN, else English (en-IN).
        val locale = if (isHindi(clean)) Locale("hi", "IN") else Locale("en", "IN")
        val res = t.setLanguage(locale)
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            // Fall back to the default locale if Hindi/English data is missing.
            t.language = Locale.getDefault()
        }
        t.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "mika_${System.currentTimeMillis()}")
    }

    fun setVoiceOn(on: Boolean) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_VOICE, on).apply()
        if (!on) tts?.stop()
    }

    // ---- VOICE CLONE: record HIS voice, so Mika can speak in it ----
    // He records a short sample (30s, speaking normally in Hindi/English).
    // Mika saves it and sends it to Ghost; Ghost builds the voice clone
    // (free, on a GPU) and sends the clone back — then Mika speaks in
    // HIS voice, not the system voice.
    private var recorder: android.media.MediaRecorder? = null
    private var recordingPath: String? = null

    fun startVoiceRecord(): String {
        val dir = getExternalFilesDir(null) ?: filesDir
        val path = java.io.File(dir, "mika_voice_sample.m4a").absolutePath
        return try {
            recorder = android.media.MediaRecorder().apply {
                setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
                setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
                setOutputFile(path)
                prepare()
                start()
            }
            recordingPath = path
            "Recording shuru — 30 second bolo (Hindi ya English, normal awaaz me). Phir 'record stop' bolo."
        } catch (e: Exception) {
            "Record nahi ho paya: ${e.message} (mic permission chahiye)"
        }
    }

    fun stopVoiceRecord(): String {
        return try {
            recorder?.stop()
            recorder?.release()
            recorder = null
            val path = recordingPath
            if (path != null) {
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_VOICE_SAMPLE, path).apply()
                "Record ho gaya: $path — Ghost ko bhej raha hu, voice clone banega."
            } else "Record nahi hua."
        } catch (e: Exception) {
            recorder = null
            "Record ruk nahi paya: ${e.message}"
        }
    }

    override fun onDestroy() {
        tts?.shutdown()
        try { recorder?.release() } catch (e: Exception) { }
        if (current == this) current = null
        super.onDestroy()
    }

    private lateinit var statusView: TextView
    private lateinit var deviceIdView: TextView
    private lateinit var workerUrlInput: EditText
    private lateinit var keyInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        setContentView(R.layout.activity_main)
        initTts()

        statusView = findViewById(R.id.status)
        deviceIdView = findViewById(R.id.deviceId)
        workerUrlInput = findViewById(R.id.workerUrl)
        keyInput = findViewById(R.id.key)

        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var deviceId = prefs.getString(KEY_DEVICE_ID, null)
        if (deviceId.isNullOrEmpty()) {
            deviceId = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, deviceId).apply()
        }
        deviceIdView.text = "Device ID: $deviceId"
        workerUrlInput.setText(prefs.getString(KEY_WORKER_URL, ""))
        keyInput.setText(prefs.getString(KEY_KEY, ""))

        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "Accessibility me Mika ko ON karo", Toast.LENGTH_LONG).show()
        }
        findViewById<Button>(R.id.btnCopyId).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(
                android.content.ClipData.newPlainText("device id", deviceId)
            )
            Toast.makeText(this, "Device ID copy ho gaya", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnSave).setOnClickListener {
            prefs.edit()
                .putString(KEY_WORKER_URL, workerUrlInput.text.toString().trim())
                .putString(KEY_KEY, keyInput.text.toString().trim())
                .apply()
            Toast.makeText(this, "Save ho gaya", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            val url = workerUrlInput.text.toString().trim()
            val key = keyInput.text.toString().trim()
            if (url.isEmpty() || key.isEmpty()) {
                Toast.makeText(this, "Pehle Worker URL aur Key bharo", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            prefs.edit()
                .putString(KEY_WORKER_URL, url)
                .putString(KEY_KEY, key)
                .putBoolean(KEY_BRIDGE_ON, true)
                .apply()
            BridgeService.start(this)
            Toast.makeText(this, "Bridge on — Ghost ab phone chala sakta hai", Toast.LENGTH_LONG).show()
            refreshStatus()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            prefs.edit().putBoolean(KEY_BRIDGE_ON, false).apply()
            BridgeService.stop(this)
            Toast.makeText(this, "Bridge band", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }
        // 3-line menu (☰, like the Muse chat): connect/setup lives behind
        // it, separate from the chat screen. Chat shows nothing else.
        findViewById<Button>(R.id.btnMenu).setOnClickListener {
            findViewById<android.view.View>(R.id.chatView).visibility = android.view.View.GONE
            findViewById<android.view.View>(R.id.setupView).visibility = android.view.View.VISIBLE
        }
        findViewById<Button>(R.id.btnBackToChat).setOnClickListener {
            findViewById<android.view.View>(R.id.setupView).visibility = android.view.View.GONE
            findViewById<android.view.View>(R.id.chatView).visibility = android.view.View.VISIBLE
        }
        // Type karke Ghost ko bolo: message Worker ko jata hai, Ghost use
        // padhkar Mika ko batata hai kya karna hai.
        findViewById<Button>(R.id.btnSendMessage).setOnClickListener {
            val input = findViewById<EditText>(R.id.messageInput)
            val text = input.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(this, "Pehle kuch type karo", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val url = workerUrlInput.text.toString().trim()
            val key = keyInput.text.toString().trim()
            if (url.isEmpty() || key.isEmpty()) {
                Toast.makeText(this, "Pehle Worker URL aur Key bharo", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            // KHUD: Mika understands the order itself first ("page check
            // kar" = full audit, "pura room audit kar" = room audit).
            // Only if it cannot understand does it ask Ghost.
            addChatMessage(text, mine = true)
            input.text.clear()
            val handled = BridgeService.interpretAndRun(this, text)
            if (handled) {
                addChatMessage("Mika khud kar raha hai", mine = false)
            } else {
                BridgeService.sendUserMessage(this, text)
                addChatMessage("Ghost ko bhej diya", mine = false)
            }
        }
        // Mic button: bolke bolo (Hindi) — phone tumhari awaaz ko text me
        // badal deta hai, phir wahi text Mika ko jata hai (khud samjhe ya
        // Ghost ko bheje). Android ka built-in voice recognition hai.
        findViewById<Button>(R.id.btnMic).setOnClickListener {
            val intent = android.content.Intent(
                android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH
            ).apply {
                putExtra(
                    android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "Bolo — Mika sun raha hai")
            }
            try {
                startActivityForResult(intent, REQUEST_VOICE)
            } catch (e: Exception) {
                Toast.makeText(this, "Voice input is phone me nahi hai", Toast.LENGTH_LONG).show()
            }
        }
        refreshStatus()
        loadAppList()
    }

    /** Add one chat bubble — just like the Muse chat: his message on the
     *  right (purple), Mika/Ghost's reply on the left (grey). */
    fun addChatMessage(text: String, mine: Boolean) {
        val chatList = findViewById<LinearLayout>(R.id.chatList) ?: return
        val bubble = TextView(this)
        bubble.text = text
        bubble.textSize = 15f
        bubble.setPadding(24, 16, 24, 16)
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = 8
            if (mine) {
                gravity = android.view.Gravity.END
                setBackgroundResource(R.drawable.bubble_mine)
                bubble.setTextColor(android.graphics.Color.WHITE)
            } else {
                gravity = android.view.Gravity.START
                setBackgroundResource(R.drawable.bubble_theirs)
                bubble.setTextColor(android.graphics.Color.BLACK)
            }
        }
        bubble.layoutParams = params
        chatList.addView(bubble)
        // New message -> scroll to the bottom, like a real chat.
        val scroll = findViewById<android.widget.ScrollView>(R.id.chatScroll)
        scroll?.post { scroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (current == this) current = null
    }

    /** Voice result: jo bola, wahi text ban gaya. Use message input me
     *  daal do — phir tum Send dabakar bhej sakte ho, ya turant bhej do. */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VOICE && resultCode == RESULT_OK && data != null) {
            val spoken = data.getStringArrayListExtra(
                android.speech.RecognizerIntent.EXTRA_RESULTS
            )?.firstOrNull()?.trim()
            if (!spoken.isNullOrEmpty()) {
                val input = findViewById<EditText>(R.id.messageInput)
                input.setText(spoken)
                // Bolke bola = bhej bhi do (khud samjhe ya Ghost ko jaye).
                findViewById<Button>(R.id.btnSendMessage).performClick()
            }
        }
    }

    /** Show all launchable installed apps; tap one to open it. */
    private fun loadAppList() {
        val container = findViewById<LinearLayout>(R.id.appList)
        container.removeAllViews()
        val pm: PackageManager = packageManager
        val apps = try {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .sortedBy { (it.loadLabel(pm)?.toString() ?: it.packageName).lowercase() }
        } catch (e: Exception) {
            emptyList()
        }
        if (apps.isEmpty()) {
            val tv = TextView(this)
            tv.text = "Koi app nahi mila"
            container.addView(tv)
            return
        }
        for (app in apps) {
            val label = app.loadLabel(pm)?.toString() ?: app.packageName
            val btn = Button(this)
            btn.text = label
            btn.setOnClickListener {
                val intent = pm.getLaunchIntentForPackage(app.packageName)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    // No Ghost commands needed: opening an app auto-starts
                    // the full audit. Mika finds every function by itself
                    // (small or big) and posts the report when done.
                    if (MikaAccessibilityService.instance != null) {
                        BridgeService.start(this)
                        Thread {
                            try { Thread.sleep(2500) } catch (e: InterruptedException) { }
                            // Start the audit from the app's own service.
                            val svc = MikaAccessibilityService.instance
                            if (svc != null) {
                                val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                                // Remember this app so typed orders ("page check
                                // kar", "pura room audit kar") know what to audit.
                                prefs.edit().putString(KEY_LAST_TARGET, app.packageName).apply()
                                val url = prefs.getString(KEY_WORKER_URL, "") ?: ""
                                val k = prefs.getString(KEY_KEY, "") ?: ""
                                val did = prefs.getString(KEY_DEVICE_ID, "") ?: ""
                                if (url.isNotBlank() && k.isNotBlank() && did.isNotBlank()) {
                                    svc.startAutoAudit(app.packageName, 150) { report ->
                                        try {
                                            val result = org.json.JSONObject().apply {
                                                put("key", k)
                                                put("deviceId", did)
                                                put("commandId", "auto_audit_report")
                                                put("ok", true)
                                                put("message", "auto-audit complete")
                                                put("screen", report)
                                                put("package", MikaAccessibilityService.currentPackage)
                                            }
                                            CommandClient.postJson(url, "/result", result)
                                        } catch (e: Exception) { }
                                        // Report in the chat too — what was
                                        // audited, what was NOT, all in
                                        // detail, so he can read it in Mika.
                                        runOnUiThread { addChatMessage(report, mine = false) }
                                    }
                                    runOnUiThread {
                                        Toast.makeText(this, "Auto-audit shuru — $label", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }.start()
                    }
                } else {
                    Toast.makeText(this, "Ye app khul nahi raha", Toast.LENGTH_SHORT).show()
                }
            }
            container.addView(btn)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        loadAppList()
    }

    private fun refreshStatus() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val a11yOn = MikaAccessibilityService.instance != null
        val bridgeOn = prefs.getBoolean(KEY_BRIDGE_ON, false)
        val urlSet = !TextUtils.isEmpty(prefs.getString(KEY_WORKER_URL, ""))
        val keySet = !TextUtils.isEmpty(prefs.getString(KEY_KEY, ""))
        statusView.text = buildString {
            append("Accessibility: ").append(if (a11yOn) "ON" else "OFF").append('\n')
            append("Bridge: ").append(if (bridgeOn) "ON" else "OFF").append('\n')
            append("Worker URL: ").append(if (urlSet) "set hai" else "nahi bhara").append('\n')
            append("Key: ").append(if (keySet) "set hai" else "nahi bhara").append('\n')
            append("App: ").append(MikaAccessibilityService.currentPackage.ifEmpty { "-" })
        }
    }
}
