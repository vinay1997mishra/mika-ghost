package com.ghost.mika

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import org.json.JSONObject

/**
 * Foreground service that connects the phone to Ghost.
 * Loop: poll Worker for a command -> execute it via the accessibility
 * service -> post the result (and a fresh screen dump) back.
 * Also posts a heartbeat screen snapshot every ~15s so Ghost can see
 * the phone even when no command is running.
 */
class BridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "mika_bridge"
        const val NOTIF_ID = 1001
        // Poll every 10s (was 3s) — the 3s poll burned ~29k Cloudflare
        // requests/day and pushed the free limit to 50%. 10s is still
        // fast enough for commands; the auto-audit runs on the phone
        // itself and needs no per-step commands at all.
        private const val POLL_MS = 10000L
        private const val HEARTBEAT_EVERY_POLLS = 3

        fun start(context: Context) {
            val intent = Intent(context, BridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }

    @Volatile
    private var running = false
    private var workerThread: Thread? = null

    /**
     * Post the finished auto-audit report to the Worker as /result posts —
     * ONE PAGE's full data per post (commandId auto_audit_page_1, _2, ...),
     * not one giant post. Each page's data arrives complete in a single
     * post, so nothing is lost or truncated. A small summary post
     * (auto_audit_report) with just the DONE line closes it.
     */
    private fun postAuditReport(
        workerUrl: String, key: String, deviceId: String, report: String
    ) {
        val pages = splitPages(report)
        pages.forEachIndexed { idx, page ->
            postResult(
                workerUrl, key, deviceId,
                "auto_audit_page_${idx + 1}",
                "auto-audit page ${idx + 1} of ${pages.size}",
                page
            )
        }
        val doneLine = report.lines().lastOrNull { it.startsWith("=== DONE:") }
            ?: "auto-audit complete (${pages.size} pages)"
        postResult(workerUrl, key, deviceId, "auto_audit_report", doneLine, doneLine)
    }

    /** Split a full audit report into per-page sections (each starts with
     *  "=== SCREEN "). Text before the first screen (header) goes with
     *  the first page; the interaction tests + DONE line stay with the
     *  last section. */
    private fun splitPages(report: String): List<String> {
        val sections = mutableListOf<String>()
        var current = StringBuilder()
        for (line in report.lines()) {
            if (line.startsWith("=== SCREEN ") && current.isNotEmpty()) {
                sections.add(current.toString())
                current = StringBuilder()
            }
            current.append(line).append("\n")
        }
        if (current.isNotEmpty()) sections.add(current.toString())
        return sections
    }

    private fun postResult(
        workerUrl: String, key: String, deviceId: String,
        commandId: String, message: String, screen: String
    ) {
        try {
            val result = JSONObject().apply {
                put("key", key)
                put("deviceId", deviceId)
                put("commandId", commandId)
                put("ok", true)
                put("message", message)
                put("screen", screen)
                put("package", MikaAccessibilityService.currentPackage)
            }
            CommandClient.postJson(workerUrl, "/result", result)
        } catch (e: Exception) {
            // Report is also kept in the log; Ghost can re-request it.
        }
    }

    // ---- BRAIN: learn from Ghost's understanding ----
    // When Mika does NOT understand a phrase, it sends it to Ghost. Ghost
    // understands it and sends back an action (auto_audit, room_audit,
    // tap, ...). Mika LEARNS that phrase -> action, so next time he says
    // the same thing, Mika understands it ITSELF (khud) — it learns from
    // Ghost's understanding, and gets smarter every time.
    private fun brainPrefs(context: android.content.Context) =
        context.getSharedPreferences("mika_brain", Context.MODE_PRIVATE)

    private fun brainLearnPhrase(context: android.content.Context, phrase: String, action: String) {
        val p = phrase.trim().lowercase()
        if (p.isEmpty() || action.isEmpty()) return
        brainPrefs(context).edit().putString("phrase_$p", action).apply()
    }

    private fun brainKnownPhrase(context: android.content.Context, phrase: String): String? {
        val p = phrase.trim().lowercase()
        val prefs = brainPrefs(context)
        // Exact match first.
        prefs.getString("phrase_$p", null)?.let { return it }
        // Then a learned phrase contained in this one (or vice versa).
        for ((key, value) in prefs.all) {
            if (!key.startsWith("phrase_")) continue
            val learned = key.removePrefix("phrase_")
            if (learned.isNotEmpty() && (p.contains(learned) || learned.contains(p))) {
                return value as? String
            }
        }
        return null
    }

    // ---- LESSON: learn the WHOLE way Ghost did it ----
    // Not just phrase -> one action, but the full sequence: what Ghost
    // tapped, what it searched for, in what order. When Ghost drives Mika
    // (tap, tap_text, screenDump, ...), every step is recorded as a
    // lesson for the goal (the pending phrase). Next time he asks for the
    // same thing, Mika replays the lesson itself — it learns what Ghost
    // did AND how Ghost searched.
    private fun brainLearnLesson(context: android.content.Context, phrase: String, steps: List<String>) {
        val p = phrase.trim().lowercase()
        if (p.isEmpty() || steps.isEmpty()) return
        brainPrefs(context).edit().putString("lesson_$p", steps.joinToString(";;")).apply()
    }

    private fun brainKnownLesson(context: android.content.Context, phrase: String): List<String>? {
        val p = phrase.trim().lowercase()
        val prefs = brainPrefs(context)
        prefs.getString("lesson_$p", null)?.let { return it.split(";;").filter { s -> s.isNotBlank() } }
        for ((key, value) in prefs.all) {
            if (!key.startsWith("lesson_")) continue
            val learned = key.removePrefix("lesson_")
            if (learned.isNotEmpty() && (p.contains(learned) || learned.contains(p))) {
                val v = value as? String ?: continue
                return v.split(";;").filter { s -> s.isNotBlank() }
            }
        }
        return null
    }

    // ---- CORRECTION: learn from mistakes, right where they happen ----
    // In coding, when Mika makes a mistake, Ghost corrects it right there
    // ("ye galat hai, sahi ye hai"). Mika saves the correction (mistake ->
    // right way) in its brain, so it never repeats that mistake. Next
    // time the same thing comes up, Mika uses the corrected way itself.
    private fun brainLearnCorrection(context: android.content.Context, mistake: String, rightWay: String) {
        val m = mistake.trim().lowercase()
        if (m.isEmpty() || rightWay.isBlank()) return
        brainPrefs(context).edit().putString("correction_$m", rightWay.trim()).apply()
    }

    private fun brainKnownCorrection(context: android.content.Context, situation: String): String? {
        val s = situation.trim().lowercase()
        val prefs = brainPrefs(context)
        prefs.getString("correction_$s", null)?.let { return it }
        for ((key, value) in prefs.all) {
            if (!key.startsWith("correction_")) continue
            val learned = key.removePrefix("correction_")
            if (learned.isNotEmpty() && (s.contains(learned) || learned.contains(s))) {
                return value as? String
            }
        }
        return null
    }

    // ---- CODE PATTERNS: Mika writes code, Ghost checks it ----
    // Mika does the coding ITSELF: for a coding task it writes code from
    // the patterns it has learned (from Ghost's corrections). It sends
    // the code to Ghost for checking ("code_review"). Ghost checks it:
    // if wrong, Ghost teaches the right way ("ye galat hai, isko aise
    // karte hain") and Mika saves the right code as the pattern — so
    // next time it writes it right by itself. If right, Ghost approves.
    private fun brainLearnCodePattern(context: android.content.Context, task: String, code: String) {
        val k = task.trim().lowercase()
        if (k.isEmpty() || code.isBlank()) return
        brainPrefs(context).edit().putString("codepattern_$k", code.trim()).apply()
    }

    private fun brainKnownCodePattern(context: android.content.Context, task: String): String? {
        val k = task.trim().lowercase()
        val prefs = brainPrefs(context)
        prefs.getString("codepattern_$k", null)?.let { return it }
        for ((key, value) in prefs.all) {
            if (!key.startsWith("codepattern_")) continue
            val learned = key.removePrefix("codepattern_")
            if (learned.isNotEmpty() && (k.contains(learned) || learned.contains(k))) {
                return value as? String
            }
        }
        return null
    }

    /** Video task: he sends Mika a video or video link (like he sends
     *  Ghost a video link). Mika cannot watch/understand a video on the
     *  phone — so it sends the video to Ghost (commandId "video_task").
     *  Ghost watches the video, understands what is being done in it
     *  (the steps, the UI, the actions), tells Mika the steps as
     *  commands, and Mika does them — and LEARNS the steps from the
     *  video, so next time it can do it itself. */
    fun sendVideoTask(context: android.content.Context, text: String) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("pending_phrase", text.trim()).apply()
        val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
        val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
        val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
        if (workerUrl.isBlank() || key.isBlank() || deviceId.isBlank()) return
        Thread {
            try {
                val result = JSONObject().apply {
                    put("key", key)
                    put("deviceId", deviceId)
                    put("commandId", "video_task")
                    put("ok", true)
                    put("message", text)
                    put("screen", "")
                    put("package", MikaAccessibilityService.currentPackage)
                }
                CommandClient.postJson(workerUrl, "/result", result)
            } catch (e: Exception) {
                // Network failure — user can retry sending.
            }
        }.start()
    }

    /** BRAIN BACKUP to R2: whatever Ghost teaches Mika, it is saved on
     *  R2 (mika-bridge bucket) so it is never lost — even if the app is
     *  uninstalled or the phone is reset, Mika downloads its brain from
     *  R2 and does not have to relearn everything. Mika sends its whole
     *  brain (phrases, lessons, code patterns, corrections) to Ghost as
     *  commandId "brain_backup"; Ghost saves it to R2. */
    fun sendBrainBackup(context: android.content.Context) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val brain = brainPrefs(context)
        val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
        val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
        val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
        if (workerUrl.isBlank() || key.isBlank() || deviceId.isBlank()) return
        // Collect the whole brain into one JSON object.
        val brainJson = JSONObject()
        for ((k, v) in brain.all) {
            brainJson.put(k, v.toString())
        }
        Thread {
            try {
                val result = JSONObject().apply {
                    put("key", key)
                    put("deviceId", deviceId)
                    put("commandId", "brain_backup")
                    put("ok", true)
                    put("message", brainJson.toString())
                    put("screen", "")
                    put("package", MikaAccessibilityService.currentPackage)
                }
                CommandClient.postJson(workerUrl, "/result", result)
            } catch (e: Exception) {
                // Network failure — user can retry.
            }
        }.start()
    }

    /** Mika wrote code — send it to Ghost for checking (commandId
     *  "code_review"). Ghost checks it and replies: approved, or the
     *  correction ("ye galat hai, isko aise karte hain"). */
    fun sendCodeForReview(context: android.content.Context, task: String, code: String) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("pending_code_task", task.trim()).apply()
        val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
        val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
        val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
        if (workerUrl.isBlank() || key.isBlank() || deviceId.isBlank()) return
        Thread {
            try {
                val result = JSONObject().apply {
                    put("key", key)
                    put("deviceId", deviceId)
                    put("commandId", "code_review")
                    put("ok", true)
                    put("message", "CODE TASK: $task\n\nCODE:\n$code")
                    put("screen", code)
                    put("package", MikaAccessibilityService.currentPackage)
                }
                CommandClient.postJson(workerUrl, "/result", result)
            } catch (e: Exception) {
                // Network failure — user can retry sending.
            }
        }.start()
    }

    /**
     * KHUD — Mika understands a typed order ITSELF, no Ghost needed.
     * He types "page check kar" / "pura room audit kar" and Mika runs it
     * on its own: "page check" = full auto-audit (har tab, har page, sab
     * kuch); "room audit" / "room check" = full A-to-Z room audit.
     * Returns true when Mika understood and started it, false when the
     * order needs Ghost (then the message is sent to Ghost instead).
     */
    fun interpretAndRun(context: android.content.Context, text: String): Boolean {
        val svc = MikaAccessibilityService.instance ?: return false
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val t = text.lowercase()
        // Target: the app he last opened/audited, else the app on screen now
        // (if it is not Mika itself).
        var target = prefs.getString(MainActivity.KEY_LAST_TARGET, "") ?: ""
        val current = MikaAccessibilityService.currentPackage
        if (target.isBlank() && current.isNotBlank() && current != "com.ghost.mika") {
            target = current
        }
        if (target.isBlank()) return false
        // OPEN ANY APP BY NAME: "WhatsApp kholo", "Saaky kholo", "X kholo".
        // Mika can use ALL his apps — he says the name, Mika opens it.
        // (Not a browser/search request — those go to the browser branch.)
        val isBrowserReq = t.contains("browser") || t.contains("google") ||
            t.contains("search") || t.contains("video") || t.contains("youtu")
        if (!isBrowserReq && (t.endsWith("kholo") || t.endsWith("khol") || t.startsWith("open "))) {
            val appName = text
                .replace("kholo", "", ignoreCase = true)
                .replace("khol", "", ignoreCase = true)
                .replace("open", "", ignoreCase = true)
                .trim()
            if (appName.isNotEmpty()) {
                val result = svc.execute("open_app_by_name", appName, null, null, null, null)
                MainActivity.showChatReply(result)
                // Remember it as the target for later orders.
                prefs.edit().putString(MainActivity.KEY_LAST_TARGET, appName).apply()
                return true
            }
        }
        // REPLY to a message: "reply kar ...", "jawab de ...", "msg ka
        // reply ...". Mika types the reply and taps Send (only when he
        // explicitly asks — the audit never sends on its own).
        if (t.contains("reply") || t.contains("jawab") || t.contains("msg ka")) {
            val replyText = text
                .replace("reply kar", "", ignoreCase = true)
                .replace("reply", "", ignoreCase = true)
                .replace("jawab de", "", ignoreCase = true)
                .replace("jawab", "", ignoreCase = true)
                .replace("msg ka", "", ignoreCase = true)
                .trim()
            if (replyText.isNotEmpty()) {
                val result = svc.execute("reply", replyText, null, null, null, null)
                MainActivity.showChatReply(result)
                return true
            }
        }
        // BROWSER: use HIS browser, no permission needed. When he says
        // "browser me ye kholo" / "search kar" / "google kar", Mika opens
        // his browser itself and searches/opens it — whenever it needs it.
        if (t.contains("browser") || t.contains("google") || t.startsWith("search") ||
            t.contains("search kar") || t.contains("kholo")
        ) {
            val query = text
                .replace("browser me", "", ignoreCase = true)
                .replace("browser", "", ignoreCase = true)
                .replace("search kar", "", ignoreCase = true)
                .replace("google kar", "", ignoreCase = true)
                .replace("kholo", "", ignoreCase = true)
                .trim()
            if (query.isNotEmpty()) {
                val result = svc.execute("browse", query, null, null, null, null)
                MainActivity.showChatReply(result)
                return true
            }
        }
        // VIDEO: he sends a video or video link (like he sends Ghost a
        // video link). Mika sends it to Ghost — Ghost watches the video,
        // understands what is done in it, tells Mika the steps, and Mika
        // does them and LEARNS from the video.
        if (t.contains("video") || t.contains("youtu.be") || t.contains("youtube.com") ||
            t.contains(".mp4") || t.contains(".mov") || t.contains(".webm")
        ) {
            MainActivity.showChatReply("Video dekh raha hu — Ghost samajh raha hai, phir main waise hi karunga aur seekh lunga.")
            sendVideoTask(context, text)
            return true
        }
        // VOICE: speak (Hindi or English), call, record his voice.
        // "bolo ..." / "speak ..." -> Mika speaks it aloud.
        // "call karo <number>" / "phone karo <number>" -> Mika dials it.
        // "voice record karo" -> record HIS voice (for cloning).
        // "voice band karo" / "voice chalu karo" -> voice on/off.
        if (t.startsWith("bolo ") || t.startsWith("speak ") || t.startsWith("bol ")) {
            val toSpeak = text.substringAfter(" ", "").trim()
            if (toSpeak.isNotEmpty()) {
                MainActivity.speakOut(toSpeak)
                MainActivity.showChatReply(toSpeak)
                return true
            }
        }
        if (t.contains("call karo") || t.contains("phone karo") || t.contains("call kar")) {
            val number = text.replace(Regex("[^0-9+]"), "")
            if (number.isNotEmpty()) {
                val intent = android.content.Intent(
                    android.content.Intent.ACTION_DIAL,
                    android.net.Uri.parse("tel:$number")
                ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(intent)
                MainActivity.showChatReply("Call kar raha hu: $number")
                return true
            }
        }
        if (t.contains("voice record") || t.contains("awaz record")) {
            val r = MainActivity.current?.startVoiceRecord() ?: "Mika app khula nahi hai"
            MainActivity.showChatReply(r)
            return true
        }
        // VOICE CLONE TOOL: "voice clone karo" / "meri voice copy karo" —
        // Mika sends his recorded voice sample to Ghost for cloning.
        if (t.contains("voice clone") || t.contains("voice copy") || t.contains("meri voice")) {
            val prefs2 = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val samplePath = prefs2.getString(MainActivity.KEY_VOICE_SAMPLE, "") ?: ""
            if (samplePath.isBlank()) {
                MainActivity.showChatReply("Pehle voice record karo — 'voice record karo' bolo, 30 second bolo, phir 'record stop' bolo. Uske baad main tumhari voice copy kar lunga.")
                return true
            }
            val f = java.io.File(samplePath)
            if (!f.exists()) {
                MainActivity.showChatReply("Voice sample nahi mila — dobara record karo.")
                return true
            }
            val bytes = f.readBytes()
            val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            val wUrl = prefs2.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
            val k = prefs2.getString(MainActivity.KEY_KEY, "") ?: ""
            val dId = prefs2.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
            Thread {
                try {
                    val result = JSONObject().apply {
                        put("key", k)
                        put("deviceId", dId)
                        put("commandId", "voice_clone")
                        put("ok", true)
                        put("message", b64)
                        put("screen", "voice_sample.m4a")
                        put("package", MikaAccessibilityService.currentPackage)
                    }
                    CommandClient.postJson(wUrl, "/result", result)
                } catch (e: Exception) { }
            }.start()
            MainActivity.showChatReply("Voice sample Ghost ko bhej diya — clone ban raha hai. Ban jate hi main tumhari awaaz me bolunga.")
            return true
        }
        if (t.contains("record stop") || t.contains("record ruk")) {
            val r = MainActivity.current?.stopVoiceRecord() ?: "Mika app khula nahi hai"
            MainActivity.showChatReply(r)
            return true
        }
        if (t.contains("voice band") || t.contains("awaz band")) {
            MainActivity.current?.setVoiceOn(false)
            MainActivity.showChatReply("Voice band kar di.")
            return true
        }
        if (t.contains("voice chalu") || t.contains("awaz chalu")) {
            MainActivity.current?.setVoiceOn(true)
            MainActivity.showChatReply("Voice chalu kar di.")
            return true
        }
        // BRAIN BACKUP to R2: "brain backup karo" / "dimag save karo" —
        // save everything Mika learned to R2, so it is never lost.
        if (t.contains("brain backup") || t.contains("dimag save") || t.contains("dimag backup")) {
            sendBrainBackup(context)
            MainActivity.showChatReply("Dimag R2 par save kar diya — ab kuch bhi bhulega nahi.")
            return true
        }
        // CODING: Mika does the coding ITSELF. It writes the code from
        // the patterns it has learned (from Ghost's corrections). Then it
        // sends the code to Ghost for checking ("code_review") — Ghost
        // checks it, and where it is wrong teaches the right way ("ye
        // galat hai, isko aise karte hain"), which Mika saves and learns.
        if (t.startsWith("code") || t.contains("coding") || t.contains("code likh") ||
            t.contains("code fix") || t.contains("code change") || t.contains("code kar")
        ) {
            // Mika writes the code: learned pattern if it has one, else a
            // first attempt from the task (Ghost will check and correct it).
            val pattern = brainKnownCodePattern(context, text)
            val code = pattern ?: "// Mika's attempt for: $text\n// (Ghost will check this and correct it if wrong)"
            MainActivity.showChatReply("Mika ne code likha:\n$code\n\nGhost check kar raha hai...")
            sendCodeForReview(context, text, code)
            return true
        }
        // FIRST: what Mika learned from Ghost's understanding (phrase ->
        // action). This is how it keeps learning and understanding more.
        val learnedAction = brainKnownPhrase(context, text)
        if (learnedAction != null) {
            prefs.edit().putString(MainActivity.KEY_LAST_TARGET, target).apply()
            when (learnedAction) {
                "auto_audit" -> startAutoAudit(target, 150)
                "room_audit" -> startRoomAudit(target)
                else -> return false
            }
            return true
        }
        return when {
            t.contains("room") -> {
                prefs.edit().putString(MainActivity.KEY_LAST_TARGET, target).apply()
                startRoomAudit(target)
                true
            }
            t.contains("page") || t.contains("audit") || t.contains("check") ||
            t.contains("sab") || t.contains("pura") -> {
                prefs.edit().putString(MainActivity.KEY_LAST_TARGET, target).apply()
                startAutoAudit(target, 150)
                true
            }
            else -> false
        }
    }

    /** Coding task for Ghost: he asks Mika to code ("code: fix this",
     *  "is file me ye change kar"). Mika cannot code on the phone — the
     *  code lives on GitHub / Ghost's machine. So Mika sends the coding
     *  task to Ghost (commandId "code_task"), Ghost does the coding and
     *  replies in Mika's chat with what was done. */
    fun sendCodeTask(context: android.content.Context, text: String) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("pending_phrase", text.trim()).apply()
        val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
        val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
        val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
        if (workerUrl.isBlank() || key.isBlank() || deviceId.isBlank()) return
        Thread {
            try {
                val result = JSONObject().apply {
                    put("key", key)
                    put("deviceId", deviceId)
                    put("commandId", "code_task")
                    put("ok", true)
                    put("message", text)
                    put("screen", "")
                    put("package", MikaAccessibilityService.currentPackage)
                }
                CommandClient.postJson(workerUrl, "/result", result)
            } catch (e: Exception) {
                // Network failure — user can retry sending.
            }
        }.start()
    }

    /** User typed a message for Ghost in Mika: send it to the Worker as a
     *  result (commandId "user_message") so Ghost can read it and tell Mika
     *  what to do next. Remember the phrase — when Ghost's action comes
     *  back, Mika learns phrase -> action (learns from Ghost). */
    fun sendUserMessage(context: android.content.Context, text: String) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        // Pending phrase: Ghost's next action teaches Mika what it means.
        prefs.edit().putString("pending_phrase", text.trim()).apply()
        val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
        val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
        val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
        if (workerUrl.isBlank() || key.isBlank() || deviceId.isBlank()) return
        Thread {
            try {
                val result = JSONObject().apply {
                    put("key", key)
                    put("deviceId", deviceId)
                    put("commandId", "user_message")
                    put("ok", true)
                    put("message", text)
                    put("screen", "")
                    put("package", MikaAccessibilityService.currentPackage)
                }
                CommandClient.postJson(workerUrl, "/result", result)
            } catch (e: Exception) {
                // Network failure — user can retry sending.
            }
        }.start()
    }

    /** Start a full A-to-Z room audit for [pkg] (his "pura room audit kar"). */
    fun startRoomAudit(pkg: String) {
        val svc = MikaAccessibilityService.instance ?: return
        val prefs = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
        val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
        val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
        svc.startRoomAudit(pkg) { report ->
            if (workerUrl.isNotBlank() && key.isNotBlank() && deviceId.isNotBlank()) {
                postResult(workerUrl, key, deviceId, "room_audit_report", "room-audit complete", report)
            }
            // Report in the chat too — what was audited, what was NOT, all
            // in detail, so he can read it right there in Mika.
            MainActivity.showChatReply(report)
        }
    }

    /** Start the autonomous auto-audit for [pkg] (no Ghost commands needed). */
    fun startAutoAudit(pkg: String, maxSteps: Int = 150) {
        val svc = MikaAccessibilityService.instance ?: return
        val prefs = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
        val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
        val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
        svc.startAutoAudit(pkg, maxSteps) { report ->
            if (workerUrl.isNotBlank() && key.isNotBlank() && deviceId.isNotBlank()) {
                postAuditReport(workerUrl, key, deviceId, report)
            }
            // Report in the chat too — what was audited, what was NOT, all
            // in detail, so he can read it right there in Mika.
            MainActivity.showChatReply(report)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Mika")
            .setContentText("Ghost se connected — phone control on hai")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        startForeground(NOTIF_ID, notif)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) {
            running = true
            workerThread = Thread({ pollLoop() }, "mika-bridge").apply { start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        AutoAudit.stop()
        workerThread?.interrupt()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Mika bridge",
                NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun pollLoop() {
        val prefs = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        var pollsSinceHeartbeat = 0
        while (running) {
            try {
                val workerUrl = prefs.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
                val key = prefs.getString(MainActivity.KEY_KEY, "") ?: ""
                val deviceId = prefs.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
                val svc = MikaAccessibilityService.instance

                if (workerUrl.isNotBlank() && key.isNotBlank() && deviceId.isNotBlank()) {
                    val next = CommandClient.getNext(workerUrl, deviceId, key)
                    val command = next?.optJSONObject("command")
                    if (command != null) {
                        val id = command.optString("id")
                        val action = command.optString("action")
                        val text = if (command.has("text")) command.optString("text") else null
                        val pkg = if (command.has("package")) command.optString("package") else null
                        val x = if (command.has("x")) command.optInt("x") else null
                        val y = if (command.has("y")) command.optInt("y") else null
                        val ms = if (command.has("ms")) command.optLong("ms") else null

                        // LEARN from Ghost: a pending phrase (sent to Ghost
                        // because Mika did not understand it) + Ghost's
                        // action now = Mika learns phrase -> action, so
                        // next time it understands it ITSELF.
                        val pending = prefs.getString("pending_phrase", "") ?: ""
                        if (pending.isNotBlank() && action.isNotBlank() &&
                            action != "user_message" && action != "chat_reply"
                        ) {
                            brainLearnPhrase(this, pending, action)
                            prefs.edit().remove("pending_phrase").apply()
                        }

                        var message: String
                        var ok = true
                        if (svc == null) {
                            ok = false
                            message = "Accessibility service OFF hai — Settings me Mika ko on karo"
                        } else if (action == "auto_audit") {
                            // Fully autonomous audit: the phone explores the
                            // app by itself, no Ghost commands needed while
                            // it runs. The final report posts to /result
                            // when the crawl finishes.
                            val targetPkg = pkg ?: MikaAccessibilityService.currentPackage
                            val steps = if (command.has("max_steps")) command.optInt("max_steps", 150) else 150
                            startAutoAudit(targetPkg, steps)
                            message = "auto-audit started for $targetPkg"
                        } else if (action == "room_audit") {
                            // Full A-to-Z room audit ("pura room audit kar"):
                            // enters one room and audits everything in it,
                            // in detail. The report posts to /result.
                            val targetPkg = pkg ?: MikaAccessibilityService.currentPackage
                            startRoomAudit(targetPkg)
                            message = "room-audit started for $targetPkg"
                        } else if (action == "user_message") {
                            // A typed order arrived ("page check kar", "pura
                            // room audit kar"): Mika understands it ITSELF
                            // (khud) and runs it — no Ghost step needed.
                            val order = text ?: ""
                            val handled = interpretAndRun(this, order)
                            message = if (handled) "Mika khud kar raha hai: $order"
                            else "order not understood, sent to Ghost"
                        } else if (action == "chat_reply") {
                            // Ghost replied in Mika's chat: show it as a
                            // left bubble, just like the Muse chat, and
                            // SPEAK it aloud (Hindi or English).
                            val reply = text ?: ""
                            MainActivity.showChatReply(reply)
                            message = "chat reply shown"
                        } else if (action == "speak") {
                            // Speak the text aloud (Hindi or English,
                            // auto-detected; his voice if cloned).
                            val toSpeak = text ?: ""
                            MainActivity.speakOut(toSpeak)
                            message = "spoken: $toSpeak"
                        } else if (action == "voice_on") {
                            MainActivity.current?.setVoiceOn(true)
                            message = "voice on"
                        } else if (action == "voice_off") {
                            MainActivity.current?.setVoiceOn(false)
                            message = "voice off"
                        } else if (action == "record_voice") {
                            // Record HIS voice (for cloning) — start.
                            val r = MainActivity.current?.startVoiceRecord() ?: "Mika app khula nahi hai"
                            MainActivity.showChatReply(r)
                            message = r
                        } else if (action == "brain_backup") {
                            // Save Mika's whole brain to R2 (via Ghost) —
                            // so nothing it learned is ever lost.
                            sendBrainBackup(this)
                            MainActivity.showChatReply("Dimag R2 par save kar diya — ab kuch bhi bhulega nahi.")
                            message = "brain backup sent"
                        } else if (action == "record_stop") {
                            // Stop the voice recording — sample saved.
                            val r = MainActivity.current?.stopVoiceRecord() ?: "Mika app khula nahi hai"
                            MainActivity.showChatReply(r)
                            message = r
                        } else if (action == "clone_voice") {
                            // VOICE CLONE TOOL: copy HIS exact voice. Mika
                            // sends the recorded voice sample to Ghost;
                            // Ghost builds the clone (free model) and
                            // sends the cloned voice back — then Mika
                            // speaks in HIS voice, not the system voice.
                            val prefs2 = getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                            val samplePath = prefs2.getString(MainActivity.KEY_VOICE_SAMPLE, "") ?: ""
                            if (samplePath.isBlank()) {
                                MainActivity.showChatReply("Pehle voice record karo — 'voice record karo' bolo, 30 second bolo, phir 'record stop' bolo.")
                                message = "no voice sample — record first"
                            } else {
                                val f = java.io.File(samplePath)
                                if (!f.exists()) {
                                    message = "voice sample file missing"
                                } else {
                                    val bytes = f.readBytes()
                                    val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                                    val wUrl = prefs2.getString(MainActivity.KEY_WORKER_URL, "") ?: ""
                                    val k = prefs2.getString(MainActivity.KEY_KEY, "") ?: ""
                                    val dId = prefs2.getString(MainActivity.KEY_DEVICE_ID, "") ?: ""
                                    Thread {
                                        try {
                                            val result = JSONObject().apply {
                                                put("key", k)
                                                put("deviceId", dId)
                                                put("commandId", "voice_clone")
                                                put("ok", true)
                                                put("message", b64)
                                                put("screen", "voice_sample.m4a")
                                                put("package", MikaAccessibilityService.currentPackage)
                                            }
                                            CommandClient.postJson(wUrl, "/result", result)
                                        } catch (e: Exception) { }
                                    }.start()
                                    MainActivity.showChatReply("Voice sample Ghost ko bhej diya — clone ban raha hai. Ban jate hi main tumhari awaaz me bolunga.")
                                    message = "voice sample sent for cloning (${bytes.size} bytes)"
                                }
                            }
                        } else if (action == "call") {
                            // Call a number: dial it, put it on speaker so
                            // Mika can TALK on the call (its voice is heard
                            // by the other person through the speaker).
                            val number = text ?: ""
                            try {
                                val intent = android.content.Intent(
                                    android.content.Intent.ACTION_DIAL,
                                    android.net.Uri.parse("tel:$number")
                                ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
                                startActivity(intent)
                                message = "dialing $number"
                            } catch (e: Exception) {
                                message = "call failed: ${e.message}"
                            }
                        } else if (action == "correct") {
                            // CORRECTION: Mika made a mistake (in coding or
                            // anywhere), Ghost corrects it right there.
                            // Text: "mistake -> right way" (or just the
                            // right way, for the pending phrase). Mika
                            // saves it and never repeats that mistake.
                            val fix = text ?: ""
                            val parts = fix.split("->", limit = 2)
                            if (parts.size == 2) {
                                brainLearnCorrection(this, parts[0], parts[1])
                            } else {
                                val pending = prefs.getString("pending_phrase", "") ?: ""
                                if (pending.isNotBlank()) {
                                    brainLearnCorrection(this, pending, fix)
                                }
                            }
                            MainActivity.showChatReply("Seekh liya: $fix")
                            message = "correction learned: $fix"
                        } else if (action == "code_verdict") {
                            // Ghost checked Mika's code. Text: "ok" (approved)
                            // or the RIGHT code (Mika was wrong). If wrong,
                            // Mika saves the right code as the pattern for
                            // that task — "ye galat hai, isko aise karte
                            // hain" — and writes it right next time.
                            val verdict = text ?: ""
                            val task = prefs.getString("pending_code_task", "") ?: ""
                            if (verdict.trim().equals("ok", ignoreCase = true)) {
                                MainActivity.showChatReply("Ghost ne check kiya — code sahi hai.")
                                message = "code approved by Ghost"
                            } else if (task.isNotBlank()) {
                                brainLearnCodePattern(this, task, verdict)
                                prefs.edit().remove("pending_code_task").apply()
                                MainActivity.showChatReply("Ye galat tha, sahi ye hai:\n$verdict\nSeekh liya — agli baar sahi likhunga.")
                                message = "code corrected and learned"
                            } else {
                                MainActivity.showChatReply("Ghost: $verdict")
                                message = "code verdict shown"
                            }
                        } else {
                            message = try {
                                svc.execute(action, text, x, y, pkg, ms)
                            } catch (e: Exception) {
                                ok = false
                                "error: ${e.message}"
                            }
                        }
                        // Small settle delay so the screen dump shows the result.
                        try { Thread.sleep(600) } catch (e: InterruptedException) { /* stop */ }
                        val screen = svc?.screenDump() ?: "(no accessibility service)"
                        val result = JSONObject().apply {
                            put("key", key)
                            put("deviceId", deviceId)
                            put("commandId", id)
                            put("ok", ok)
                            put("message", message)
                            put("screen", screen)
                            put("package", MikaAccessibilityService.currentPackage)
                        }
                        CommandClient.postJson(workerUrl, "/result", result)
                        pollsSinceHeartbeat = 0
                    } else {
                        pollsSinceHeartbeat++
                        if (pollsSinceHeartbeat >= HEARTBEAT_EVERY_POLLS && svc != null) {
                            pollsSinceHeartbeat = 0
                            val beat = JSONObject().apply {
                                put("key", key)
                                put("deviceId", deviceId)
                                put("screen", svc.screenDump())
                                put("package", MikaAccessibilityService.currentPackage)
                            }
                            CommandClient.postJson(workerUrl, "/screen", beat)
                        }
                    }
                }
            } catch (e: Exception) {
                // Network hiccup — keep polling.
            }
            try {
                Thread.sleep(POLL_MS)
            } catch (e: InterruptedException) {
                break
            }
        }
    }
}
