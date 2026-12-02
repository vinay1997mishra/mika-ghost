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
