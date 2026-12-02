package com.ghost.mika

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Mika accessibility service — the "hands and eyes" on the MAIN screen.
 * Works on Android 10+ (minSdk 29). No virtual display, no background
 * screen: it drives the phone exactly like a person tapping the screen.
 * Ghost (the brain) sends commands through the BridgeService; this service
 * only executes them and reads the screen back.
 */
class MikaAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MikaAccessibilityService? = null
            private set

        @Volatile
        var currentPackage: String = ""
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg.isNotEmpty()) currentPackage = pkg
    }

    override fun onInterrupt() {}

    // ---- Screen reading ----

    /**
     * The root of the FOREGROUND app's window. rootInActiveWindow goes stale
     * when apps switch (it kept returning the old Chrome window after Saaky
     * opened), so pick the window that belongs to the foreground package.
     */
    private fun currentRoot(): AccessibilityNodeInfo? {
        var root: AccessibilityNodeInfo? = null
        try {
            val wins = windows
            if (wins != null) {
                for (w in wins) {
                    val r = w.root ?: continue
                    if (r.packageName?.toString() == currentPackage) { root = r; break }
                }
                if (root == null) {
                    for (w in wins) {
                        if (w.isFocused) { root = w.root; break }
                    }
                }
            }
        } catch (e: Exception) {
            // fall through to rootInActiveWindow
        }
        if (root == null) root = rootInActiveWindow
        return root
    }

    /** Compact text dump of the current screen, safe to send to Ghost. */
    fun screenDump(): String {
        val root = currentRoot()
        if (root == null) return "(no window)"
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val sb = StringBuilder()
        sb.append("package=").append(currentPackage).append("\n")
        var count = 0
        fun onScreen(r: Rect): Boolean {
            // Node must overlap the visible screen. Saaky's ViewPager lays
            // off-screen pages at negative x (e.g. -2160); those must not
            // appear in the dump or tap targets would land off-screen.
            return r.right > 0 && r.left < sw && r.bottom > 0 && r.top < sh
        }
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || count >= 300 || sb.length > 9000) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val cls = (node.className?.toString() ?: "").substringAfterLast('.')
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val flags = buildString {
                if (node.isClickable) append('C')
                if (node.isEditable) append('E')
                if (node.isScrollable) append('S')
                if (node.isCheckable) append('K')
                if (node.isFocused) append('F')
            }
            if (onScreen(rect) && (text.isNotEmpty() || desc.isNotEmpty() || flags.isNotEmpty())) {
                count++
                sb.append("  ".repeat(depth.coerceAtMost(6)))
                    .append('[').append(cls).append("] ")
                if (text.isNotEmpty()) sb.append('"').append(text.take(120)).append("\" ")
                if (desc.isNotEmpty()) sb.append('(').append(desc.take(80)).append(") ")
                sb.append('@').append(rect.left).append(',').append(rect.top)
                    .append(' ').append(rect.width()).append('x').append(rect.height())
                if (flags.isNotEmpty()) sb.append(' ').append(flags)
                sb.append('\n')
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        walk(root, 0)
        return sb.toString()
    }

    // ---- Actions ----

    /** Long-press at a point (used to open a message's delete menu). */
    fun longPressAt(x: Float, y: Float, timeoutMs: Long = 3000): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 600)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var ok = false
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true; latch.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ok
    }

    /**
     * Delete a message by its text: long-press it, tap Delete in the menu,
     * confirm if a dialog appears. Used ONLY to remove the audit's own test
     * message, so the room is exactly as it was before.
     */
    fun deleteText(text: String): Boolean {
        val root = currentRoot() ?: return false
        val node = findNode(root) { n ->
            n.text?.toString()?.contains(text) == true
        } ?: return false
        val (x, y) = centerOf(node)
        if (!longPressAt(x, y)) return false
        Thread.sleep(1200)
        if (tapText("Delete") || tapText("delete")) {
            Thread.sleep(1200)
            // Confirm dialog, if one appears.
            tapText("Confirm") || tapText("Yes") || tapText("OK")
            return true
        }
        return false
    }

    private fun tapAt(x: Float, y: Float, timeoutMs: Long = 3000): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 80)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var ok = false
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true; latch.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ok
    }

    private fun findNode(root: AccessibilityNodeInfo?, pred: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        if (pred(root)) return root
        for (i in 0 until root.childCount) {
            val found = findNode(root.getChild(i), pred)
            if (found != null) return found
        }
        return null
    }

    private fun centerOf(node: AccessibilityNodeInfo): Pair<Float, Float> {
        val r = Rect()
        node.getBoundsInScreen(r)
        return (r.centerX().toFloat()) to (r.centerY().toFloat())
    }

    fun tapText(text: String): Boolean {
        val root = currentRoot() ?: return false
        val needle = text.lowercase()
        val dm = resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        fun onScreen(n: AccessibilityNodeInfo): Boolean {
            val r = Rect()
            n.getBoundsInScreen(r)
            return r.right > 0 && r.left < sw && r.bottom > 0 && r.top < sh
        }
        val node = findNode(root) { n ->
            val t = n.text?.toString()?.lowercase().orEmpty()
            val d = n.contentDescription?.toString()?.lowercase().orEmpty()
            (t.contains(needle) || d.contains(needle)) && n.isClickable && onScreen(n)
        } ?: findNode(root) { n ->
            val t = n.text?.toString()?.lowercase().orEmpty()
            val d = n.contentDescription?.toString()?.lowercase().orEmpty()
            (t.contains(needle) || d.contains(needle)) && onScreen(n)
        } ?: return false
        val (x, y) = centerOf(node)
        return tapAt(x, y)
    }

    fun typeText(text: String): Boolean {
        val root = currentRoot() ?: return false
        val target = findNode(root) { it.isEditable && it.isFocused }
            ?: findNode(root) { it.isEditable }
            ?: return false
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
            )
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun swipeUp(): Boolean = swipe(0.5f, 0.8f, 0.5f, 0.25f)
    fun swipeDown(): Boolean = swipe(0.5f, 0.25f, 0.5f, 0.8f)
    fun swipeLeft(): Boolean = swipe(0.8f, 0.5f, 0.2f, 0.5f)
    fun swipeRight(): Boolean = swipe(0.2f, 0.5f, 0.8f, 0.5f)

    /** Long-press at a point (for context menus, drag handles). */
    fun longPressAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 800)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var ok = false
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true; latch.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        latch.await(3000, TimeUnit.MILLISECONDS)
        return ok
    }

    /** Save a screenshot to the app's files and return its path. */
    fun saveScreenshot(): String? {
        val bmp = takeScreenshotBitmap() ?: return null
        return try {
            val file = java.io.File(filesDir, "mika-shot-${System.currentTimeMillis()}.png")
            java.io.FileOutputStream(file).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp.recycle()
            file.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    private fun swipe(x1f: Float, y1f: Float, x2f: Float, y2f: Float): Boolean {
        val dm = resources.displayMetrics
        val x1 = dm.widthPixels * x1f
        val y1 = dm.heightPixels * y1f
        val x2 = dm.widthPixels * x2f
        val y2 = dm.heightPixels * y2f
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 350)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var ok = false
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true; latch.countDown()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }, null)
        latch.await(3000, TimeUnit.MILLISECONDS)
        return ok
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** Open an app by its NAME (e.g. "WhatsApp", "Saaky") — finds the
     *  installed app whose label matches and opens it. Mika can use ALL
     *  his apps, not just one: he says the name, Mika opens it. */
    fun openAppByName(name: String): String? {
        val pm = packageManager
        val query = name.trim().lowercase()
        if (query.isEmpty()) return null
        val apps = try {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
        } catch (e: Exception) {
            return null
        }
        // Exact label match first, then a label containing the name.
        val match = apps.firstOrNull {
            (it.loadLabel(pm)?.toString() ?: "").lowercase() == query
        } ?: apps.firstOrNull {
            (it.loadLabel(pm)?.toString() ?: "").lowercase().contains(query)
        } ?: apps.firstOrNull { it.packageName.lowercase().contains(query) }
        if (match == null) return null
        return if (openApp(match.packageName)) match.packageName else null
    }

    fun openApp(packageName: String): Boolean {
        return try {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
                ?: Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    setPackage(packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---- Auto-audit support (v6) ----

    /** Public root for the AutoAudit crawler. */
    fun currentRootPublic(): AccessibilityNodeInfo? = currentRoot()

    /**
     * Take a screenshot of the current display and return it as a software
     * Bitmap (so pixels can be read), or null if it fails. Used by the
     * auto-audit to read the COLOUR of buttons, logos and frames — the
     * Accessibility API never gives colours, so a screenshot is the only
     * way to see them. Needs Android 11+ (API 30).
     */
    fun takeScreenshotBitmap(timeoutMs: Long = 5000): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var result: Bitmap? = null
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            // ScreenshotResult has NO getBitmap() — the pixels
                            // come as a HardwareBuffer; wrap it in a hardware
                            // Bitmap, copy to a software Bitmap (so pixels
                            // can be read), then release both.
                            val hwBuffer = screenshot.hardwareBuffer
                            try {
                                val hw = Bitmap.wrapHardwareBuffer(
                                    hwBuffer, screenshot.colorSpace
                                )
                                if (hw != null) {
                                    result = hw.copy(Bitmap.Config.ARGB_8888, false)
                                    hw.recycle()
                                }
                            } finally {
                                hwBuffer.close()
                            }
                        } catch (e: Exception) {
                            result = null
                        }
                        latch.countDown()
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
        } catch (e: Exception) {
            return null
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result
    }

    /** Public tap for the AutoAudit crawler. */
    fun tapXY(x: Float, y: Float): Boolean = tapAt(x, y)

    /**
     * Start the fully autonomous auto-audit. The crawler runs on its own
     * thread, finds every function in [targetPkg] by itself and calls
     * [onReport] once with the full audit. No Ghost commands are needed
     * while it runs.
     */
    fun startAutoAudit(targetPkg: String, maxSteps: Int, onReport: (String) -> Unit) {
        AutoAudit.start(this, targetPkg, maxSteps, onReport)
    }

    /** Start a full A-to-Z room audit ("pura room audit kar"). */
    fun startRoomAudit(targetPkg: String, onReport: (String) -> Unit) {
        AutoAudit.startRoomAudit(this, targetPkg, onReport)
    }

    fun stopAutoAudit() = AutoAudit.stop()

    // ---- Command execution (called by BridgeService) ----

    /**
     * Execute one Ghost command. Returns a short human-readable result.
     * Command JSON: {"action":"tap_text","text":"..."} etc.
     */
    fun execute(action: String, text: String?, x: Int?, y: Int?, pkg: String?, ms: Long?): String {
        return when (action) {
            "tap" -> if (x != null && y != null) {
                if (tapAt(x.toFloat(), y.toFloat())) "tapped $x,$y" else "tap failed"
            } else "tap needs x,y"
            "tap_text" -> if (!text.isNullOrEmpty()) {
                if (tapText(text)) "tapped \"$text\"" else "no clickable \"$text\" found"
            } else "tap_text needs text"
            "type" -> if (text != null) {
                if (typeText(text)) "typed \"$text\"" else "no editable field found"
            } else "type needs text"
            "scroll_down" -> if (swipeUp()) "scrolled down" else "scroll failed"
            "scroll_up" -> if (swipeDown()) "scrolled up" else "scroll failed"
            "back" -> if (goBack()) "back" else "back failed"
            "home" -> if (goHome()) "home" else "home failed"
            "open_app" -> if (!pkg.isNullOrEmpty()) {
                if (openApp(pkg)) "opened $pkg" else "cannot open $pkg"
            } else "open_app needs package"
            // Open ANY of his apps by NAME ("WhatsApp kholo", "Saaky kholo").
            "open_app_by_name" -> if (!text.isNullOrEmpty()) {
                val opened = openAppByName(text)
                if (opened != null) "opened $text ($opened)" else "app not found: \"$text\""
            } else "open_app_by_name needs an app name"
            // REPLY to a message: type the reply and tap Send. Only when
            // he explicitly asks Mika to reply — the auto-audit never taps
            // Send on its own (safety). The reply text comes from him (or
            // from Ghost). If no Send button is found, the text stays typed
            // so he can tap Send himself.
            "reply" -> if (!text.isNullOrEmpty()) {
                val typed = typeText(text)
                if (!typed) "reply failed: no message field found"
                else {
                    Thread.sleep(500)
                    val sent = tapText("Send") || tapText("send") || tapText("SEND")
                    if (sent) "reply sent: \"$text\"" else "reply typed (Send button not found — tap Send yourself): \"$text\""
                }
            } else "reply needs the reply text"
            "wait" -> {
                Thread.sleep(ms ?: 1000L)
                "waited ${ms ?: 1000}ms"
            }
            "screen" -> "screen captured"
            // ---- New tools (so Mika can use them itself) ----
            "screenshot" -> {
                // Take a real screenshot, save it on the phone, return path.
                val path = saveScreenshot()
                if (path != null) "screenshot saved: $path" else "screenshot failed"
            }
            "find_text" -> if (!text.isNullOrEmpty()) {
                // Search the screen for text: does it exist, and where?
                val dump = screenDump()
                val found = dump.contains(text, ignoreCase = true)
                if (found) {
                    val line = dump.lines().firstOrNull { it.contains(text, ignoreCase = true) } ?: ""
                    "found \"$text\" on screen: ${line.trim().take(120)}"
                } else "not found on screen: \"$text\""
            } else "find_text needs text"
            "swipe" -> when (text?.lowercase()) {
                "left" -> if (swipeLeft()) "swiped left" else "swipe failed"
                "right" -> if (swipeRight()) "swiped right" else "swipe failed"
                "up" -> if (swipeUp()) "swiped up" else "swipe failed"
                "down" -> if (swipeDown()) "swiped down" else "swipe failed"
                else -> "swipe needs direction: left/right/up/down"
            }
            "long_press" -> if (x != null && y != null) {
                if (longPressAt(x.toFloat(), y.toFloat())) "long-pressed $x,$y" else "long-press failed"
            } else if (!text.isNullOrEmpty()) {
                // Long-press on a label: find it, then long-press its centre.
                val dump = screenDump()
                val line = dump.lines().firstOrNull { it.contains(text, ignoreCase = true) }
                val m = line?.let { Regex("@(\\d+),(\\d+)").find(it) }
                if (m != null) {
                    val lx = m.groupValues[1].toFloat()
                    val ly = m.groupValues[2].toFloat()
                    if (longPressAt(lx, ly)) "long-pressed \"$text\"" else "long-press failed"
                } else "no clickable \"$text\" found"
            } else "long_press needs x,y or text"
            "app_info" -> {
                val pkg = currentPackage
                val label = try {
                    val ai = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(ai)?.toString() ?: pkg
                } catch (e: Exception) { pkg }
                val version = try {
                    packageManager.getPackageInfo(pkg, 0).versionName ?: "?"
                } catch (e: Exception) { "?" }
                "app: $label ($pkg) v$version"
            }
            // ---- Browser: use HIS browser, no permission needed ----
            // Mika uses his browser (Chrome) whenever it needs it — to
            // search the web, open a page, look something up — without
            // asking him each time (his order: "Browser mera use kare,
            // bina meri permission ke jab bhi isko jarurt ho").
            "browse" -> if (!text.isNullOrEmpty()) {
                val url = if (text.startsWith("http://") || text.startsWith("https://")) {
                    text
                } else if (text.contains(".") && !text.contains(" ")) {
                    "https://$text"
                } else {
                    // Search query -> Google search in his browser.
                    "https://www.google.com/search?q=" +
                        java.net.URLEncoder.encode(text, "UTF-8")
                }
                try {
                    val intent = android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(url)
                    ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
                    startActivity(intent)
                    "browser me khola: $url"
                } catch (e: Exception) {
                    "browser khol nahi paya: ${e.message}"
                }
            } else "browse needs a URL or search text"
            "stop_audit" -> {
                AutoAudit.stop()
                "auto-audit stopped"
            }
            else -> "unknown action: $action"
        }
    }
}
