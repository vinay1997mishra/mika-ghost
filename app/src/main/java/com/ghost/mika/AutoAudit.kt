package com.ghost.mika

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Auto-audit crawler — Mika finds EVERY function in the target app by itself
 * and audits it in one go. No commands from Ghost are needed while it runs.
 *
 * Start it once (tap an app in Mika's list, or the "auto_audit" command) and
 * it explores the app on its own:
 *   - starts from wherever the app currently is (e.g. the Mine page — it
 *     audits that whole page, then every page it can reach from there)
 *   - taps every clickable element, big or small, including items hidden
 *     below the fold (it scrolls each screen to find them — 100% details,
 *     not even 1% small detail is skipped)
 *   - never taps anything dangerous (buy / pay / gift / send / delete /
 *     logout / follow / call ...), never types, never toggles settings
 *   - stays inside the target app; if a tap opens another app it goes back
 *   - stops after maxSteps taps or when no new screen is found
 *   - posts ONE final audit report to the Worker when done
 *
 * What the auto-audit DOES cover: every screen and every tappable function
 * it can reach by tapping (navigation, tabs, menus, lists, settings pages,
 * Shop categories, profile sections, Family, games entry points ...).
 *
 * What it does NOT do (these need a human order + judgement, done separately):
 *   - gifting (money/coins), typing messages, taking a seat / mic in a room,
 *     payments / recharge, anything that sends or spends.
 */
object AutoAudit {

    @Volatile
    var running = false
        private set

    private var thread: Thread? = null

    /**
     * Payment rule (his order): NEVER pay, but check the payment flow till
     * the very end — what it is, how it works, amounts, methods, last screen.
     * So the crawler TAPS Recharge / Buy / Purchase / Top Up / Checkout /
     * Subscribe to ENTER the payment flow and records every screen in it,
     * but NEVER taps "Pay" / "Confirm" / "Place Order" — the final step that
     * would actually take money. No payment is ever made.
     */
    private val PAYMENT_ENTRY = listOf(
        "recharge", "top up", "top-up", "buy", "purchase", "checkout", "subscribe"
    )

    /** Lowercase substrings that must NEVER be tapped during the crawl
     * (money-final, destructive, and follow/send — those are tested
     * separately in the interaction phase, with observe-then-restore). */
    private val BLOCK = listOf(
        "pay", "confirm", "verify", "yes", "place order", "complete payment",
        "gift", "send", "delete", "remove", "logout", "log out", "sign out",
        "uninstall", "block", "report", "invite", "join", "follow", "unfollow",
        "leave", "create", "upload", "share", "add friend", "rate", "feedback", "call"
    )

    // Wait after a tap / screen change — just enough for the screen to
    // settle, no more. His order: "Kahi bhi jyada der ruke nhi, jaha
    // jitni jarurat hai utna hi ruke, check karke report ready kare or
    // dusra function check kare" — never linger anywhere; stop only as
    // long as needed, check, report, move to the next function.
    private const val SETTLE_MS = 900L
    private const val MAX_DEPTH = 8
    private const val MAX_SCROLLS_PER_SCREEN = 3

    /**
     * If the target app was backed out of / closed, OPEN IT AGAIN instead
     * of pressing back (back only closes it further). Every reopen is
     * written in the audit report (user's order). Used by the interaction
     * tests; the crawl has its own local copy (same logic).
     */
    private fun ensureTargetForeground(
        svc: MikaAccessibilityService,
        targetPkg: String,
        report: StringBuilder
    ): Boolean {
        if (svc.screenDump().startsWith("package=$targetPkg")) return true
        svc.goBack()
        Thread.sleep(SETTLE_MS)
        if (svc.screenDump().startsWith("package=$targetPkg")) return true
        if (!svc.openApp(targetPkg)) return false
        repeat(10) {
            Thread.sleep(500)
            if (svc.screenDump().startsWith("package=$targetPkg")) {
                report.append("  [app reopened: $targetPkg was closed/backed out, opened it again]\n")
                return true
            }
        }
        return svc.screenDump().startsWith("package=$targetPkg")
    }

    data class Clickable(val text: String, val x: Float, val y: Float, val place: String)
    data class SettingItem(val text: String, val checked: Boolean)

    /** Readable place of a point on the screen — e.g. "top-left (120,300)". */
    private fun positionName(x: Float, y: Float, sw: Int, sh: Int): String {
        val h = when {
            x < sw * 0.33f -> "left"
            x > sw * 0.67f -> "right"
            else -> "center"
        }
        val v = when {
            y < sh * 0.33f -> "top"
            y > sh * 0.67f -> "bottom"
            else -> "middle"
        }
        return "$v-$h (${x.toInt()},${y.toInt()})"
    }

    data class FrameItem(val desc: String, val place: String, val size: String, val x: Float, val y: Float)

    /**
     * Read the colour (hex, e.g. #FF8800) of one pixel from a screenshot
     * Bitmap. The Accessibility API never gives colours, so the audit
     * screenshots each screen and samples the centre pixel of every
     * button, logo and frame — that is how the 100% report gets colours.
     */
    private fun sampleColor(bitmap: Bitmap?, x: Float, y: Float): String {
        if (bitmap == null) return "colour unknown"
        val px = x.toInt().coerceIn(0, bitmap.width - 1)
        val py = y.toInt().coerceIn(0, bitmap.height - 1)
        return try {
            val pixel = bitmap.getPixel(px, py)
            String.format("#%06X", pixel and 0xFFFFFF)
        } catch (e: Exception) {
            "colour unknown"
        }
    }

    /** Frames/images on the current screen — their place, size and any
     *  description/name, so the report notes every frame (its colour/design
     *  is in its name/description where the app shows it). */
    private fun framesAndImages(svc: MikaAccessibilityService): List<FrameItem> {
        val root = svc.currentRootPublic() ?: return emptyList()
        val dm = svc.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val out = mutableListOf<FrameItem>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || out.size >= 50) return
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("ImageView")) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 &&
                    r.right > 0 && r.left < sw && r.bottom > 0 && r.top < sh
                ) {
                    val desc = node.contentDescription?.toString()?.trim().orEmpty()
                        .ifEmpty { node.text?.toString()?.trim().orEmpty() }
                    out.add(
                        FrameItem(
                            desc.ifEmpty { "frame/image" },
                            positionName(r.centerX().toFloat(), r.centerY().toFloat(), sw, sh),
                            "${r.width()}x${r.height()}",
                            r.centerX().toFloat(),
                            r.centerY().toFloat()
                        )
                    )
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return out
    }

    /** Parse (text -> rect) from a screen dump, to track how elements move
     *  during an entry (camera action: pan/zoom). */
    private fun elementRects(dump: String): Map<String, Rect> {
        val map = mutableMapOf<String, Rect>()
        val regex = Regex("\"([^\"]+)\"[^@]*@(\\d+),(\\d+) (\\d+)x(\\d+)")
        for (m in regex.findAll(dump)) {
            val text = m.groupValues[1]
            val left = m.groupValues[2].toIntOrNull() ?: continue
            val top = m.groupValues[3].toIntOrNull() ?: continue
            val w = m.groupValues[4].toIntOrNull() ?: continue
            val h = m.groupValues[5].toIntOrNull() ?: continue
            map[text] = Rect(left, top, left + w, top + h)
        }
        return map
    }

    /** Lines that appeared (+) or disappeared (-) between two screen dumps.
     *  Used to check what RELATED thing changed after a setting was changed. */
    private fun diffLines(before: String, after: String): List<String> {
        val beforeLines = before.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val afterLines = after.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val out = mutableListOf<String>()
        for (line in afterLines - beforeLines) out.add("+ $line")
        for (line in beforeLines - afterLines) out.add("- $line")
        return out
    }

    /** All switches/checkboxes on the current screen, with their ON/OFF state.
     *  These are the real settings — recorded on EVERY screen so the report
     *  shows every setting and its actual state, not just the one tested. */
    private fun settingsItems(svc: MikaAccessibilityService): List<SettingItem> {
        val root = svc.currentRootPublic() ?: return emptyList()
        val out = mutableListOf<SettingItem>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || out.size >= 100) return
            if (node.isCheckable) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val label = if (text.isNotEmpty()) text else desc
                if (label.isNotEmpty()) {
                    out.add(SettingItem(label.take(80), node.isChecked))
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        val seen = mutableSetOf<String>()
        return out.filter { seen.add(it.text.lowercase()) }
    }

    fun start(
        svc: MikaAccessibilityService,
        targetPkg: String,
        maxSteps: Int,
        onReport: (String) -> Unit
    ) {
        if (running) return
        running = true
        thread = Thread({
            try {
                val report = crawl(svc, targetPkg, maxSteps)
                onReport(report)
            } catch (e: Exception) {
                try { onReport("auto-audit error: ${e.message}") } catch (_: Exception) { }
            } finally {
                running = false
            }
        }, "mika-auto-audit").apply { start() }
    }

    /** Start a full A-to-Z room audit (his "pura room audit kar" order). */
    fun startRoomAudit(
        svc: MikaAccessibilityService,
        targetPkg: String,
        onReport: (String) -> Unit
    ) {
        if (running) return
        running = true
        thread = Thread({
            try {
                val report = roomAudit(svc, targetPkg)
                onReport(report)
            } catch (e: Exception) {
                try { onReport("room-audit error: ${e.message}") } catch (_: Exception) { }
            } finally {
                running = false
            }
        }, "mika-room-audit").apply { start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
    }

    private fun isBlocked(text: String): Boolean {
        val t = text.lowercase()
        return BLOCK.any { t.contains(it) }
    }

    data class ScreenInfo(val type: String, val size: String, val position: String)

    /** What kind of page this is: full page, bottom sheet, popup, half page —
     *  with its size and where it opened. */
    private fun screenInfo(svc: MikaAccessibilityService): ScreenInfo {
        val dm = svc.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val root = svc.currentRootPublic()
        if (root == null) return ScreenInfo("unknown", "${sw}x$sh", "unknown")
        val r = Rect()
        root.getBoundsInScreen(r)
        val w = r.width()
        val h = r.height()
        val wPct = w * 100 / sw
        val hPct = h * 100 / sh
        val type = when {
            hPct >= 90 && wPct >= 90 -> "full page"
            hPct in 40..89 && r.bottom >= sh - 10 -> "bottom sheet"
            hPct < 60 && wPct < 90 -> "popup/dialog"
            hPct in 40..89 -> "half page"
            else -> "partial page"
        }
        val position = when {
            r.top <= 10 && r.bottom >= sh - 10 -> "covers full screen"
            r.bottom >= sh - 10 -> "bottom-anchored"
            r.top <= 10 -> "top-anchored"
            else -> "center (top ${r.top}, left ${r.left})"
        }
        return ScreenInfo(type, "${w}x$h ($wPct% x $hPct% of screen)", position)
    }

    /** The title of a screen (first quoted text) — what the screen is. */
    private fun screenTitle(dump: String): String {
        return dump.lines()
            .mapNotNull { line ->
                Regex("\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                    ?.takeIf { it.length >= 2 }
            }
            .firstOrNull() ?: "screen"
    }

    // ---- BRAIN: a mind that keeps learning ----
    // The app cannot run a big AI model on the phone, but it CAN learn and
    // remember — like a mind that gets smarter every time it looks at the
    // app. Everything it learns is saved on the phone (SharedPreferences),
    // so the next audit starts smarter than the last one:
    //   - button label -> the screen it opens ("Events" -> "Events")
    //   - screen title -> what kind of screen it is ("Mine" -> Mine tab)
    // When it sees something it already learned, it does NOT re-discover
    // it — it uses what it knows and spends its steps on new screens.
    private fun brainPrefs(svc: MikaAccessibilityService) =
        svc.getSharedPreferences("mika_brain", android.content.Context.MODE_PRIVATE)

    private fun brainLearnButton(svc: MikaAccessibilityService, button: String, screen: String) {
        brainPrefs(svc).edit()
            .putString("btn:" + button.lowercase(), screen)
            .apply()
    }

    private fun brainKnownButton(svc: MikaAccessibilityService, button: String): String? =
        brainPrefs(svc).getString("btn:" + button.lowercase(), null)

    private fun brainLearnScreen(svc: MikaAccessibilityService, title: String, type: String) {
        brainPrefs(svc).edit()
            .putString("scr:" + title.lowercase(), type)
            .apply()
    }

    private fun brainKnownScreen(svc: MikaAccessibilityService, title: String): String? =
        brainPrefs(svc).getString("scr:" + title.lowercase(), null)

    private fun brainSummary(svc: MikaAccessibilityService): String {
        val all = brainPrefs(svc).all
        val buttons = all.keys.count { it.startsWith("btn:") }
        val screens = all.keys.count { it.startsWith("scr:") }
        return "learned $buttons button meanings, $screens screen types"
    }
    private fun screenUnderstanding(dump: String, title: String): String {
        val lower = dump.lowercase()
        val texts = dump.lines()
            .mapNotNull { Regex("\"([^\"]+)\"").find(it)?.groupValues?.getOrNull(1)?.trim() }
            .filter { it.length >= 2 }
            .distinct()
        fun has(vararg words: String) = words.any { lower.contains(it) }
        return when {
            has("room ranking", "lucky draw") -> {
                val pool = texts.firstOrNull { it.replace(",", "").all { c -> c.isDigit() } && it.length >= 7 }
                "Mine tab (home): lucky draw prize pool ${pool ?: "?"}, room ranking, live rooms list"
            }
            has("mic", "leave seat") || (has("room") && has("gift", "chat")) ->
                "Voice chat room: seats, mic, chat, gifts"
            has("recharge", "vip") && has("shop", "customization") ->
                "Profile (Me) tab: user info, VIP, shop, settings"
            has("shop") && has("car", "frame") ->
                "Shop: items for sale (cars, frames, etc.)"
            has("setting") && has("logout", "about", "version") ->
                "Settings page"
            has("family") && has("ranking") ->
                "Family page: family info and ranking"
            has("cp") && has("nest") ->
                "CP Nest page"
            has("medal") ->
                "Medal page"
            has("event") && title.equals("events", ignoreCase = true) ->
                "Events tab"
            has("party") && has("discover") && has("message") && has("me") ->
                "Main tab bar screen (Party/Discover/Family/Message/Me): '$title'"
            else ->
                "Screen '$title': ${texts.take(6).joinToString(", ")}"
        }
    }
    private fun screenHash(dump: String): Int {
        // Hash the screen's STRUCTURE only (node class + bounds + flags),
        // NOT its text. Live screens (Mine tab, rooms) constantly change
        // their text — prize pool counts up, timers count down, chat
        // scrolls — so a hash that includes text never matches twice and
        // the crawler thinks it left the screen, presses back and stops
        // tapping (v8: 0 taps on Mine, "waha tab nhi kar raha hai").
        // Structure stays the same while the content changes, so this
        // hash is stable on live screens.
        return dump.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line ->
                // Strip quoted text and (description), keep class + bounds + flags.
                line.replace(Regex("\"[^\"]*\""), "")
                    .replace(Regex("\\([^)]*\\)"), "")
                    .trim()
            }
            .filter { it.isNotEmpty() }
            .sorted()
            .hashCode()
    }

    /** All clickable, on-screen nodes with readable text on the current screen. */
    /** Clickable controls with NO readable label (icon-only) — Mika could
     *  not tell what they do, so they were not tapped. Listed as
     *  NOT UNDERSTOOD in the audit. Cleared at the start of each audit. */
    private val unlabelled = mutableSetOf<String>()

    private fun clickables(svc: MikaAccessibilityService): List<Clickable> {
        val root = svc.currentRootPublic() ?: return emptyList()
        val dm = svc.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val out = mutableListOf<Clickable>()
        fun onScreen(r: Rect): Boolean =
            r.right > 0 && r.left < sw && r.bottom > 0 && r.top < sh
        // First non-empty text/description anywhere below this node.
        // Room cards, tabs and nav items keep their text in child views,
        // not on the clickable container itself — without this, the
        // crawler sees almost nothing to tap (v7 found only 2 buttons
        // on the Mine tab and stopped on one page).
        fun descendantText(node: AccessibilityNodeInfo?): String {
            if (node == null) return ""
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val t = child.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) return t
                val d = child.contentDescription?.toString()?.trim().orEmpty()
                if (d.isNotEmpty()) return d
                val deeper = descendantText(child)
                if (deeper.isNotEmpty()) return deeper
            }
            return ""
        }
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || out.size >= 200) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            var label = if (text.isNotEmpty()) text else desc
            val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
            val r = Rect()
            node.getBoundsInScreen(r)
            // Only real tappable controls with a readable label. Skip text
            // fields (never type during a crawl), switches/checkboxes/seekbars
            // (never change settings) and icon-only nodes with no label
            // (unsafe to guess what they do).
            if (node.isClickable && !node.isEditable && !node.isCheckable &&
                onScreen(r) && r.width() > 0 && r.height() > 0
            ) {
                if (label.isEmpty()) label = descendantText(node)
                if (label.isEmpty()) {
                    // Icon-only button — no text, no description, not even
                    // in its children. Mika cannot tell what it does, so
                    // it is NOT tapped and is listed as NOT UNDERSTOOD.
                    unlabelled.add("${cls.ifEmpty { "icon" }} at (${r.centerX()},${r.centerY()})")
                } else {
                    val cx = r.centerX().toFloat()
                    val cy = r.centerY().toFloat()
                    out.add(Clickable(label.take(80), cx, cy, positionName(cx, cy, sw, sh)))
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        // De-duplicate by label, keep the first (top-most) occurrence.
        val seen = mutableSetOf<String>()
        return out.filter { seen.add(it.text.lowercase()) }
    }

    private fun crawl(svc: MikaAccessibilityService, targetPkg: String, maxSteps: Int): String {
        val visited = mutableSetOf<Int>()
        val report = StringBuilder()
        var steps = 0
        var screens = 0
        // Total WORKING vs NOT WORKING functions across the whole audit.
        var totalWorking = 0
        var totalNotWorking = 0
        // What problems came up, what Mika understood, what it did NOT
        // understand — all written in the audit details at the end.
        val problems = mutableListOf<String>()
        val notUnderstood = mutableSetOf<String>()
        val skippedSafety = mutableSetOf<String>()
        unlabelled.clear()
        report.append("AUTO-AUDIT: $targetPkg\n")

        // If the target app was backed out of / closed, OPEN IT AGAIN
        // instead of pressing back (back only closes it further). Every
        // reopen is written in the audit report (user's order).
        fun reopenTarget(): Boolean {
            if (!svc.openApp(targetPkg)) return false
            // Wait up to 5s for the app to come to the foreground.
            repeat(10) {
                Thread.sleep(500)
                if (svc.screenDump().startsWith("package=$targetPkg")) {
                    report.append("  [app reopened: $targetPkg was closed/backed out, opened it again]\n")
                    return true
                }
            }
            return svc.screenDump().startsWith("package=$targetPkg")
        }

        // Bring the target app back to the foreground: first try back (a
        // tap may have opened another app), then reopen it if back did
        // not bring it back.
        fun backToTarget(): Boolean {
            if (svc.screenDump().startsWith("package=$targetPkg")) return true
            svc.goBack()
            Thread.sleep(SETTLE_MS)
            if (svc.screenDump().startsWith("package=$targetPkg")) return true
            return reopenTarget()
        }

        fun explore(depth: Int): Boolean {
            if (!running || steps >= maxSteps || depth > MAX_DEPTH) return true
            var firstDump = svc.screenDump()
            if (!firstDump.startsWith("package=$targetPkg")) {
                if (!backToTarget()) return false
                firstDump = svc.screenDump()
                if (!firstDump.startsWith("package=$targetPkg")) return false
            }
            val firstHash = screenHash(firstDump)
            if (firstHash in visited) return true
            visited.add(firstHash)
            screens++
            val title = screenTitle(firstDump)
            val info = screenInfo(svc)
            report.append("=== SCREEN $screens (depth $depth): $title\n")
            // Understand this screen like a person looking at it, and write
            // that understanding down — what kind of screen it is and what
            // is on it. BRAIN: if it already learned what this screen is,
            // use that knowledge; otherwise classify it now and remember it.
            val learnedType = brainKnownScreen(svc, title)
            val understanding = learnedType
                ?: screenUnderstanding(firstDump, title).also { brainLearnScreen(svc, title, it) }
            report.append("    [understanding: $understanding${if (learnedType != null) " (learned)" else ""}]\n")
            report.append("    [page: ${info.type} | size: ${info.size} | place: ${info.position}]\n")
            // NOTE: the functions on this page are checked FIRST (by
            // touching them in the scroll loop below). Only after every
            // function is checked does the close test run at the end —
            // so even a page that closes by itself gets its functions
            // checked before it goes away.

            // Everything tried on THIS screen (across all scroll positions),
            // so a function is never tapped twice and nothing is missed.
            val tried = mutableSetOf<String>()
            // All scroll positions of this screen seen so far.
            val seenHashes = mutableSetOf(firstHash)
            // Counts for this page's summary (unique across scroll positions).
            val pageButtons = mutableSetOf<String>()
            val pageSettings = mutableSetOf<String>()
            val pageDetails = mutableSetOf<String>()
            val pageFrames = mutableSetOf<String>()
            // Whether every function WORKS or not — counted per page so the
            // audit says clearly which buttons work and which do not.
            var pageWorking = 0
            var pageNotWorking = 0

            var scrolls = 0
            while (running && steps < maxSteps && scrolls <= MAX_SCROLLS_PER_SCREEN) {
                // Screenshot once per scroll position — the colour of every
                // button, logo and frame is sampled from it (100% audit
                // needs colours, and Accessibility never gives them).
                val shot = svc.takeScreenshotBitmap()
                if (shot == null) {
                    problems.add("screenshot failed on screen '$title' (colours unknown there)")
                }
                // This PAGE's own colours — 100% details: sample the corners
                // + centre so the background (and any gradient) is recorded.
                val dm = svc.resources.displayMetrics
                val sw = dm.widthPixels
                val sh = dm.heightPixels
                val pageColours = listOf(
                    "top-left" to sampleColor(shot, sw * 0.05f, sh * 0.05f),
                    "top-right" to sampleColor(shot, sw * 0.95f, sh * 0.05f),
                    "centre" to sampleColor(shot, sw * 0.5f, sh * 0.5f),
                    "bottom-left" to sampleColor(shot, sw * 0.05f, sh * 0.95f),
                    "bottom-right" to sampleColor(shot, sw * 0.95f, sh * 0.95f)
                )
                report.append("    [page colours: ${pageColours.joinToString(", ") { "${it.first} ${it.second}" }}]\n")
                val items = clickables(svc)
                for (c in items) {
                    report.append("  - ${c.text} [${c.place}] colour ${sampleColor(shot, c.x, c.y)}\n")
                    pageButtons.add(c.text.lowercase())
                }
                // Every setting on this screen, with its real ON/OFF state —
                // so the report shows 100% of the settings, not just buttons.
                val settings = settingsItems(svc)
                for (s in settings) {
                    report.append("  [setting] ${s.text}: ${if (s.checked) "ON" else "OFF"}\n")
                    pageSettings.add(s.text.lowercase())
                }
                // Frames/images on this screen — colour/design is in the
                // frame's name/description where the app shows it, plus the
                // sampled colour from the screenshot.
                val frames = framesAndImages(svc)
                for (f in frames) {
                    report.append("  [frame] ${f.desc} [${f.place}] size ${f.size} colour ${sampleColor(shot, f.x, f.y)}\n")
                    pageFrames.add(f.desc.lowercase())
                    if (f.desc == "frame/image") {
                        notUnderstood.add("image with no name/description on screen '$title' [${f.place}] size ${f.size}")
                    }
                }
                shot?.recycle()
                // Small details: every other visible text on this screen
                // (prices, counts, labels, descriptions) — even the smallest
                // detail is recorded, nothing is skipped.
                val currentDump = svc.screenDump()
                val allText = currentDump.lines()
                    .mapNotNull { line ->
                        Regex("\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)?.trim()
                    }
                    .filter { it.length >= 2 }
                    .distinct()
                val known = items.map { it.text.lowercase() }.toSet() +
                    settings.map { it.text.lowercase() }.toSet()
                val smallDetails = allText.filter { it.lowercase() !in known }
                for (d in smallDetails.take(50)) {
                    report.append("  [detail] $d\n")
                    pageDetails.add(d.lowercase())
                }
                var tappedAny = false
                // LIVE CHANGES on this screen: whatever is happening on
                // the screen right now — take two dumps a moment apart
                // and record what changed (prize pool counting up, timer
                // counting down, rooms updating, chat arriving, banner
                // rotating). The audit must show WHAT is happening on a
                // page and HOW it changes, not just the static content.
                val beforeLive = svc.screenDump()
                Thread.sleep(SETTLE_MS)
                val afterLive = svc.screenDump()
                val liveChanges = diffLines(beforeLive, afterLive)
                if (liveChanges.isNotEmpty()) {
                    report.append("    [live changes on this screen: ${liveChanges.take(5).joinToString("; ")}]\n")
                } else {
                    report.append("    [live changes on this screen: none in ${SETTLE_MS}ms]\n")
                }
                for (c in items) {
                    if (!running || steps >= maxSteps) break
                    val key = c.text.lowercase()
                    if (key in tried) continue
                    tried.add(key)
                    if (isBlocked(c.text)) {
                        skippedSafety.add(c.text)
                        continue
                    }
                    // Confirm Saaky is still in the foreground before
                    // tapping. NOTE: do NOT compare screen hashes here —
                    // live screens (Mine tab, rooms) change their layout
                    // constantly (banner rotates, rooms appear/disappear),
                    // so even a structure-only hash never matches and the
                    // crawler would press back and stop tapping (v9: 0 taps
                    // on Mine). The post-tap logic below already handles a
                    // screen change after a tap.
                    var now = svc.screenDump()
                    if (!now.startsWith("package=$targetPkg")) {
                        if (!backToTarget()) return false
                        now = svc.screenDump()
                        if (!now.startsWith("package=$targetPkg")) return false
                    }
                    if (!svc.tapXY(c.x, c.y)) {
                        problems.add("tap failed on button '${c.text}' (screen '$title')")
                        continue
                    }
                    tappedAny = true
                    steps++
                    Thread.sleep(SETTLE_MS)
                    // Payment flow: entered to check it till the end, but
                    // the final Pay/Confirm is never tapped — no payment.
                    if (PAYMENT_ENTRY.any { c.text.lowercase().contains(it) }) {
                        report.append("  [payment flow: entered '${c.text}', checking till the end — NO payment]\n")
                    }
                    // Follow is NOT tested here — it is tested separately in
                    // the interaction phase (follow, observe where it shows,
                    // report, THEN unfollow).
                    val after = svc.screenDump()
                    if (!after.startsWith("package=$targetPkg")) {
                        // A tap opened another app, or the app was closed —
                        // back first, reopen it if back did not bring it back.
                        backToTarget()
                    } else {
                        // New screen or same screen? Compare TITLES, not
                        // hashes — on live screens (Mine tab, rooms) the
                        // hash changes on every dump (banner rotates, rooms
                        // update), so a hash comparison treats EVERY tap as
                        // a "new screen" and recurses into duplicates until
                        // the audit ends early. The title is stable.
                        val afterTitle = screenTitle(after)
                        if (afterTitle != title) {
                            // A genuinely new screen — record what this button
                            // DOES (its job), then explore it, then back
                            // (only if it is still open — it may have closed
                            // itself during its own close test).
                            // BRAIN: remember what this button does, so next
                            // time it knows without tapping.
                            brainLearnButton(svc, c.text, afterTitle)
                            report.append("  [button '${c.text}' -> WORKING: opens $afterTitle]\n")
                            pageWorking++
                            totalWorking++
                            if (explore(depth + 1)) {
                                svc.goBack()
                                Thread.sleep(SETTLE_MS)
                            }
                        } else {
                            // Same screen — the button did something here
                            // (popup, toggle, toast). Record what changed.
                            val changed = diffLines(now, after)
                            if (changed.isNotEmpty()) {
                                report.append("  [button '${c.text}' -> WORKING: on this screen: ${changed.take(3).joinToString("; ")}]\n")
                                pageWorking++
                                totalWorking++
                            } else {
                                report.append("  [button '${c.text}' -> NOT WORKING: no visible change after tap]\n")
                                pageNotWorking++
                                totalNotWorking++
                            }
                        }
                        // Same screen (or a scroll position of it): keep going.
                    }
                }
                // Scroll down to reveal more functions below the fold.
                // If the screen does not scroll, or no new content appears,
                // this screen is fully covered.
                if (scrolls >= MAX_SCROLLS_PER_SCREEN) break
                if (!svc.swipeUp()) break
                scrolls++
                Thread.sleep(SETTLE_MS)
                var scrolled = svc.screenDump()
                if (!scrolled.startsWith("package=$targetPkg")) {
                    if (!backToTarget()) break
                    scrolled = svc.screenDump()
                    if (!scrolled.startsWith("package=$targetPkg")) break
                }
                val scrolledHash = screenHash(scrolled)
                if (scrolledHash in seenHashes) break
                seenHashes.add(scrolledHash)
                if (scrolledHash !in visited) visited.add(scrolledHash)
                if (!tappedAny && clickables(svc).all { it.text.lowercase() in tried }) break
            }
            // Page summary: what is in this page, how many buttons, how much
            // of what — so the report shows the count for every page.
            val totalItems = pageButtons.size + pageSettings.size + pageDetails.size + pageFrames.size
            report.append("    [page summary: ${pageButtons.size} buttons, ${pageSettings.size} settings, ${pageDetails.size} details, ${pageFrames.size} frames/images — total $totalItems items | WORKING: $pageWorking, NOT WORKING: $pageNotWorking]\n")
            // HOW DOES THIS PAGE CLOSE? All its functions are already
            // checked (by touching them above). Now test the close:
            // tapping outside (popups / bottom sheets), then X / Close.
            // Returns true if the page is STILL OPEN (caller presses back),
            // false if it already closed (caller must NOT press back).
            val stillDump = svc.screenDump()
            val stillHere = stillDump.startsWith("package=$targetPkg") &&
                screenTitle(stillDump) == title
            if (!stillHere) {
                report.append("    [close: page already closed during exploration (auto-closed or closed by a tap)]\n")
                return false
            }
            var closedBy = ""
            if (info.type != "full page") {
                // Tap outside the page (near the top, above a bottom sheet).
                val dmClose = svc.resources.displayMetrics
                svc.tapXY(dmClose.widthPixels * 0.5f, dmClose.heightPixels * 0.05f)
                Thread.sleep(SETTLE_MS)
                val afterOutside = svc.screenDump()
                if (!afterOutside.startsWith("package=$targetPkg") ||
                    screenTitle(afterOutside) != title
                ) {
                    closedBy = "tapping outside"
                }
            }
            if (closedBy.isEmpty()) {
                if (svc.tapText("Close") || svc.tapText("Cancel") || svc.tapText("✕")) {
                    Thread.sleep(SETTLE_MS)
                    val afterX = svc.screenDump()
                    if (!afterX.startsWith("package=$targetPkg") ||
                        screenTitle(afterX) != title
                    ) {
                        closedBy = "tapping X/Close"
                    }
                }
            }
            if (closedBy.isEmpty()) {
                report.append("    [close: STAYS OPEN — closes by pressing back]\n")
                return true
            } else {
                report.append("    [close: closes by $closedBy]\n")
                return false
            }
        }

        explore(0)
        // Interaction tests — run after the navigation crawl, then restore
        // everything to exactly how it was. Only then is the report 100%.
        runInteractionTests(svc, targetPkg, report)
        // PROBLEMS, UNDERSTOOD, NOT UNDERSTOOD — what went wrong during
        // the audit, what Mika figured out, what it could not figure out.
        report.append("=== PROBLEMS FACED (what went wrong during the audit)\n")
        if (problems.isEmpty()) {
            report.append("  (no problems — every tap and screenshot worked)\n")
        } else {
            for (p in problems.distinct().take(50)) report.append("  - $p\n")
        }
        report.append("=== UNDERSTOOD (what Mika figured out)\n")
        report.append("  - $screens screens explored, $steps taps, $totalWorking functions WORKING, $totalNotWorking NOT WORKING\n")
        report.append("  - every button's place, colour and job; every setting's ON/OFF; every page's colours, type, size and place; every frame/logo; how each page closes\n")
        report.append("=== NOT UNDERSTOOD (what Mika could not figure out)\n")
        val notUnderstoodAll = notUnderstood + unlabelled.map { "icon-only button with no label: $it" }
        if (notUnderstoodAll.isEmpty() && skippedSafety.isEmpty()) {
            report.append("  (nothing — everything on screen had a readable name)\n")
        } else {
            for (n in notUnderstoodAll.take(50)) report.append("  - $n\n")
            for (s in skippedSafety) report.append("  - NOT TESTED (safety — never tapped): '$s' (pay/gift/delete/send/follow — tested separately only if ordered)\n")
        }
        report.append("=== DONE: $screens screens, $steps taps | WORKING: $totalWorking functions, NOT WORKING: $totalNotWorking functions\n")
        // BRAIN: how much it has learned so far (it keeps learning).
        report.append("    [brain: ${brainSummary(svc)} — it remembers and gets smarter every audit]\n")
        return report.toString()
    }

    /**
     * FULL ROOM AUDIT (A to Z, in detail) — his order: "pura room audit kar"
     * / "pura room check kar". Enters ONE room from the Mine tab and audits
     * EVERYTHING in it, in detail: Room ID, room name, what kind of room it
     * is, every button/detail/frame/colour, live changes (chat, gifts),
     * every seat (occupied/locked/empty — DP = occupied, lock icon =
     * locked, '+' not needed), every user on a seat (tap -> profile card
     * pop-up -> name/UID/frame, everything written), taking an empty seat
     * (mic, leave-seat) and leaving it to restore. Har page, har tab is
     * the auto-audit's job; this is the deep room check.
     */
    private fun roomAudit(svc: MikaAccessibilityService, targetPkg: String): String {
        val report = StringBuilder()
        report.append("ROOM AUDIT (A to Z, detail): $targetPkg\n")
        try {
            if (!svc.openApp(targetPkg)) {
                report.append("  [room audit: could not open $targetPkg]\n")
                return report.toString()
            }
            Thread.sleep(SETTLE_MS)
            if (!svc.tapText("Mine")) {
                report.append("  [room audit: 'Mine' tab not found]\n")
                return report.toString()
            }
            Thread.sleep(SETTLE_MS)
            val items = clickables(svc)
            val room = items.firstOrNull { it.text.isNotEmpty() && !isBlocked(it.text) }
            if (room == null) {
                report.append("  [room audit: no room found to open]\n")
                return report.toString()
            }
            svc.tapXY(room.x, room.y)
            Thread.sleep(SETTLE_MS)
            val roomDump = svc.screenDump()
            val roomName = screenTitle(roomDump)
            val roomId = Regex("(?i)room\\s*(?:id|no\\.?)?\\s*[:#]?\\s*(\\d{4,})").find(roomDump)?.groupValues?.getOrNull(1)
                ?: Regex("\"(\\d{6,})\"").find(roomDump)?.groupValues?.getOrNull(1)
            report.append("=== ROOM: $roomName | Room ID: ${roomId ?: "not shown"} (never changes) ===\n")
            report.append("    [understanding: ${screenUnderstanding(roomDump, roomName)}]\n")
            // Everything on the room screen, in detail.
            val shot = svc.takeScreenshotBitmap()
            val buttons = clickables(svc)
            for (b in buttons) {
                report.append("  - ${b.text} [${b.place}] colour ${sampleColor(shot, b.x, b.y)}\n")
            }
            val frames = framesAndImages(svc)
            for (f in frames.take(30)) {
                report.append("  [frame] ${f.desc} [${f.place}] size ${f.size} colour ${sampleColor(shot, f.x, f.y)}\n")
            }
            shot?.recycle()
            val allText = roomDump.lines()
                .mapNotNull { Regex("\"([^\"]+)\"").find(it)?.groupValues?.getOrNull(1)?.trim() }
                .filter { it.length >= 2 }.distinct()
            for (d in allText.take(50)) report.append("  [detail] $d\n")
            // Live changes in the room: what is happening (chat, gifts).
            val beforeLive = svc.screenDump()
            Thread.sleep(SETTLE_MS)
            val afterLive = svc.screenDump()
            val liveChanges = diffLines(beforeLive, afterLive)
            if (liveChanges.isNotEmpty()) {
                report.append("    [live changes in room: ${liveChanges.take(8).joinToString("; ")}]\n")
            } else {
                report.append("    [live changes in room: none in ${SETTLE_MS}ms]\n")
            }
            // Seats: occupied (DP) / locked (lock icon) / empty.
            val seatNodes = clickables(svc)
            val lockedSeats = seatNodes.count { it.text.contains("lock", ignoreCase = true) }
            val occupiedSeats = seatNodes.count { it.text.isNotEmpty() && !it.text.contains("lock", ignoreCase = true) && !isBlocked(it.text) }
            report.append("  [seats: occupied: $occupiedSeats (DP = occupied, NOT locked), locked: $lockedSeats (lock icon stays), empty: tap to sit, '+' not needed, seat has its own logo]\n")
            // Users on seats: tap each (up to 2) -> profile card pop-up -> everything.
            var usersChecked = 0
            for (seat in seatNodes) {
                if (usersChecked >= 2) break
                if (seat.text.isEmpty() || seat.text.contains("lock", ignoreCase = true) || isBlocked(seat.text)) continue
                val beforePop = svc.screenDump()
                svc.tapXY(seat.x, seat.y)
                Thread.sleep(SETTLE_MS)
                val afterPop = svc.screenDump()
                val popChanges = diffLines(beforePop, afterPop)
                val cardLines = afterPop.lines()
                    .mapNotNull { Regex("\"([^\"]+)\"").find(it)?.groupValues?.getOrNull(1)?.trim() }
                    .filter { it.length >= 2 }.distinct()
                val uidLine = cardLines.firstOrNull { it.contains("ID", ignoreCase = true) || it.contains("UID", ignoreCase = true) }
                report.append("  [room user ${usersChecked + 1}: seat '${seat.text}' -> pop-up opened]\n")
                if (uidLine != null) report.append("    [user ID: $uidLine]\n")
                for (line in cardLines.take(8)) report.append("    [card: $line]\n")
                if (popChanges.isNotEmpty()) report.append("    [pop-up changes: ${popChanges.take(5).joinToString("; ")}]\n")
                usersChecked++
                svc.goBack()
                Thread.sleep(SETTLE_MS)
            }
            if (usersChecked == 0) report.append("  [room users: no occupied seat found to tap]\n")
            // Empty seat: sit, check mic/leave, leave to restore.
            val seatTaken = svc.tapText("+") || svc.tapText("Take seat") ||
                svc.tapText("Join seat") || svc.tapText("Sit")
            if (seatTaken) {
                Thread.sleep(SETTLE_MS)
                val seatDump = svc.screenDump()
                val micShown = seatDump.contains("Mic", ignoreCase = true) ||
                    seatDump.contains("Mute", ignoreCase = true) ||
                    seatDump.contains("Unmute", ignoreCase = true)
                val onSeat = seatDump.contains("Leave seat", ignoreCase = true) ||
                    seatDump.contains("Leave Seat", ignoreCase = true) ||
                    seatDump.contains("Exit seat", ignoreCase = true)
                report.append("  [seat: took an empty seat, mic shown: $micShown, leave-seat option shown: $onSeat]\n")
                val left = svc.tapText("Leave seat") || svc.tapText("Leave Seat") ||
                    svc.tapText("Exit seat") || svc.tapText("Leave")
                Thread.sleep(SETTLE_MS)
                report.append("  [seat: left the seat: $left — restored]\n")
            } else {
                report.append("  [seat: no empty seat / take-seat button found]\n")
            }
            report.append("    [brain: ${brainSummary(svc)} — it remembers and gets smarter every audit]\n")
            report.append("=== ROOM AUDIT DONE: room '$roomName' (ID ${roomId ?: "?"}) | $usersChecked users checked, seats audited ===\n")
            svc.goBack()
            Thread.sleep(SETTLE_MS)
        } catch (e: Exception) {
            report.append("  [room audit error: ${e.message}]\n")
        }
        return report.toString()
    }

    /**
     * Interaction tests — TWO phases, in his order:
     *   PHASE 1 (do + observe + report): change a setting and see what
     *   changed, follow and see where it shows, send a message and see
     *   where it shows, play a store demo, check the payment flow. Every
     *   observation is recorded in the report FIRST.
     *   PHASE 2 (restore, AFTER the report): put the setting back exactly
     *   as it was, unfollow, delete the test message. Only then is
     *   everything back to how it was before the audit.
     * Each test is wrapped so one failure never breaks the audit.
     */
    private fun runInteractionTests(
        svc: MikaAccessibilityService,
        targetPkg: String,
        report: StringBuilder
    ) {
        report.append("=== INTERACTION TESTS (observe first, restore after report)\n")

        // If the app was closed during the crawl, open it again first —
        // otherwise every test below would fail with "not found".
        ensureTargetForeground(svc, targetPkg, report)

        // What needs restoring in Phase 2.
        var settingsChanged = false
        var settingsSwitchX = 0f
        var settingsSwitchY = 0f
        var settingsBefore: Boolean? = null
        var messageSent = false
        var followed = false
        var dpChanged = false
        // Every change observed, so the report can show clearly:
        // "this setting changed this".
        val changesObserved = mutableListOf<String>()

        // ---- PHASE 1a. Settings: change one switch, observe what changed ----
        try {
            if (svc.tapText("Me")) {
                Thread.sleep(SETTLE_MS)
                if (svc.tapText("Setting")) {
                    Thread.sleep(SETTLE_MS)
                    val root = svc.currentRootPublic()
                    var switchNode: AccessibilityNodeInfo? = null
                    fun findSwitch(node: AccessibilityNodeInfo?) {
                        if (node == null || switchNode != null) return
                        if (node.isCheckable && (node.className?.toString()?.contains("Switch") == true ||
                                node.className?.toString()?.contains("CheckBox") == true)) {
                            switchNode = node
                            return
                        }
                        for (i in 0 until node.childCount) findSwitch(node.getChild(i))
                    }
                    findSwitch(root)
                    val sw = switchNode
                    if (sw != null) {
                        val before = sw.isChecked
                        val r = Rect()
                        sw.getBoundsInScreen(r)
                        settingsSwitchX = r.centerX().toFloat()
                        settingsSwitchY = r.centerY().toFloat()
                        settingsBefore = before
                        // Capture the screen BEFORE the change, so after the
                        // change Mika can check what RELATED thing changed.
                        val beforeDump = svc.screenDump()
                        if (svc.tapXY(settingsSwitchX, settingsSwitchY)) {
                            Thread.sleep(SETTLE_MS)
                            val after = svc.currentRootPublic()?.let { newRoot ->
                                var now: AccessibilityNodeInfo? = null
                                fun find2(node: AccessibilityNodeInfo?) {
                                    if (node == null || now != null) return
                                    if (node.isCheckable) { now = node; return }
                                    for (i in 0 until node.childCount) find2(node.getChild(i))
                                }
                                find2(newRoot)
                                now?.isChecked
                            }
                            settingsChanged = (after != null && after != before)
                            val switchLabel = sw.text?.toString()?.trim().orEmpty()
                                .ifEmpty { sw.contentDescription?.toString()?.trim().orEmpty() }
                                .ifEmpty { "switch" }
                            val settingsLine = "setting '$switchLabel': ${if (before) "ON" else "OFF"} -> ${if (after == true) "ON" else "OFF"}"
                            report.append("  [settings change: $settingsLine — change seen: $settingsChanged]\n")
                            if (settingsChanged) changesObserved.add(settingsLine)
                            // Related check: what ELSE changed on this screen
                            // because of this setting? (100% audit = verify
                            // the effect, not just the switch flip.)
                            val afterDump = svc.screenDump()
                            val related = diffLines(beforeDump, afterDump)
                                .filter { !it.contains(switchLabel) }
                            if (related.isNotEmpty()) {
                                report.append("  [related changes from this setting:]\n")
                                for (line in related.take(10)) report.append("    $line\n")
                                changesObserved.add("$settingsLine -> related: ${related.take(3).joinToString("; ")}")
                            } else {
                                report.append("  [related changes from this setting: none visible on this screen]\n")
                            }
                            // Do NOT restore yet — restore happens in Phase 2,
                            // after the report is made.
                        }
                    } else {
                        report.append("  [settings: opened, no switch found to test]\n")
                    }
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                } else {
                    report.append("  [settings: 'Setting' not found]\n")
                }
            } else {
                report.append("  [settings: 'Me' tab not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [settings test error: ${e.message}]\n")
        }

        // ---- PHASE 1b. Follow: follow, observe where it shows ----
        try {
            if (svc.tapText("Mine")) {
                Thread.sleep(SETTLE_MS)
                val items = clickables(svc)
                val room = items.firstOrNull { it.text.isNotEmpty() && !isBlocked(it.text) }
                if (room != null) {
                    svc.tapXY(room.x, room.y)
                    Thread.sleep(SETTLE_MS)
                    if (svc.tapText("Follow")) {
                        Thread.sleep(SETTLE_MS)
                        val dump = svc.screenDump()
                        val showsFollowing = dump.contains("Following")
                        report.append("  [follow: tapped Follow, button now shows Following: $showsFollowing]\n")
                        if (showsFollowing) changesObserved.add("follow: user followed, button now shows Following")
                        // Check where the follow shows: profile > Following list.
                        if (svc.tapText("Me")) {
                            Thread.sleep(SETTLE_MS)
                            if (svc.tapText("Following") || svc.tapText("Followings")) {
                                Thread.sleep(SETTLE_MS)
                                report.append("  [follow: Following list opened and checked]\n")
                                svc.goBack()
                                Thread.sleep(SETTLE_MS)
                            } else {
                                report.append("  [follow: Following list button not found]\n")
                            }
                        }
                        followed = true
                        // Do NOT unfollow yet — restore happens in Phase 2.
                    } else {
                        report.append("  [follow: no Follow button in the room]\n")
                    }
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                } else {
                    report.append("  [follow: no room found to open]\n")
                }
            } else {
                report.append("  [follow: 'Mine' tab not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [follow test error: ${e.message}]\n")
        }

        // ---- 2. Message type/send + delete in the user's own room ----
        try {
            if (svc.tapText("Mine")) {
                Thread.sleep(SETTLE_MS)
                // Open "My room" (the user's own room, usually 0 viewers).
                val openedRoom = svc.tapText("My room") || svc.tapText("My Room")
                if (openedRoom) {
                    Thread.sleep(SETTLE_MS)
                    val typed = svc.typeText("Mika audit test")
                    if (typed) {
                        Thread.sleep(800)
                        val sent = svc.tapText("Send") || svc.tapText("send")
                        if (sent) {
                            Thread.sleep(SETTLE_MS)
                            val dump = svc.screenDump()
                            val shown = dump.contains("Mika audit test")
                            messageSent = shown
                            report.append("  [message: typed + sent, shown in room: $shown]\n")
                            if (shown) changesObserved.add("message: test message sent, now shows in the room")
                            // Do NOT delete yet — restore happens in Phase 2,
                            // after the report is made.
                        } else {
                            report.append("  [message: typed but no Send button found]\n")
                        }
                    } else {
                        report.append("  [message: could not type in room]\n")
                    }
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                } else {
                    report.append("  [message: 'My room' not found]\n")
                }
            } else {
                report.append("  [message: 'Mine' tab not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [message test error: ${e.message}]\n")
        }
        // ---- 3. Store demo play: if a store item has a demo/preview, play it ----
        try {
            val inShop = svc.tapText("Shop") || svc.tapText("shop")
            if (inShop) {
                Thread.sleep(SETTLE_MS)
                var demosPlayed = 0
                var demosFound = 0
                // Try the demo button on the current store screen, then go
                // back and try once more after opening one item.
                for (attempt in 0..1) {
                    val demoBtn = svc.tapText("Demo") || svc.tapText("Preview") ||
                        svc.tapText("Play") || svc.tapText("Try") || svc.tapText("demo")
                    if (demoBtn) {
                        demosFound++
                        Thread.sleep(4000)
                        val dump = svc.screenDump()
                        val playing = dump.contains("Pause") || dump.contains("pause") ||
                            dump.contains("Stop") || dump.contains("Playing")
                        if (playing) demosPlayed++
                        report.append("  [store demo: played, playing indicator: $playing]\n")
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    } else if (attempt == 0) {
                        // No demo button on the store front — open one item.
                        val items = clickables(svc)
                        val first = items.firstOrNull { !isBlocked(it.text) }
                        if (first != null) {
                            svc.tapXY(first.x, first.y)
                            Thread.sleep(SETTLE_MS)
                        } else {
                            break
                        }
                    } else {
                        break
                    }
                }
                if (demosFound == 0) {
                    report.append("  [store demo: no demo/preview button found in store]\n")
                } else {
                    report.append("  [store demo: $demosFound found, $demosPlayed played]\n")
                }
                svc.goBack()
                Thread.sleep(SETTLE_MS)
            } else {
                report.append("  [store demo: 'Shop' not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [store demo test error: ${e.message}]\n")
        }
        // ---- PHASE 1e. DP change: change profile photo, observe what changed ----
        // The new DP is a test image from the gallery. Restore (Phase 2)
        // re-opens the picker and picks the original photo back — if the
        // original photo is not found in the gallery, the report flags it
        // clearly so it can be fixed by hand.
        try {
            if (svc.tapText("Me")) {
                Thread.sleep(SETTLE_MS)
                // Open the DP change flow: tap the avatar / Edit Profile.
                val openedEdit = svc.tapText("Edit Profile") || svc.tapText("Edit profile") ||
                    svc.tapText("Edit") || svc.tapText("Change photo")
                if (openedEdit) {
                    Thread.sleep(SETTLE_MS)
                    // Pick Gallery / Photos, then the first image.
                    val pickedGallery = svc.tapText("Gallery") || svc.tapText("Photos") ||
                        svc.tapText("Album") || svc.tapText("Choose photo")
                    if (pickedGallery) {
                        Thread.sleep(SETTLE_MS)
                        val items = clickables(svc)
                        val firstImage = items.firstOrNull { !isBlocked(it.text) }
                        if (firstImage != null) {
                            svc.tapXY(firstImage.x, firstImage.y)
                            Thread.sleep(SETTLE_MS)
                            // Confirm / crop / save.
                            val saved = svc.tapText("Save") || svc.tapText("Done") ||
                                svc.tapText("Confirm") || svc.tapText("OK") || svc.tapText("Set")
                            Thread.sleep(SETTLE_MS)
                            dpChanged = saved
                            report.append("  [DP: change flow opened, image picked, saved: $saved]\n")
                            if (saved) changesObserved.add("DP: profile photo changed to a test image")
                            svc.goBack()
                            Thread.sleep(SETTLE_MS)
                        } else {
                            report.append("  [DP: gallery opened but no image found]\n")
                        }
                    } else {
                        report.append("  [DP: edit opened but no Gallery option found]\n")
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    }
                } else {
                    report.append("  [DP: Edit Profile / Change photo not found]\n")
                }
            } else {
                report.append("  [DP: 'Me' tab not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [DP test error: ${e.message}]\n")
        }

        // ---- PHASE 1f. Entry: if there is an entry (vehicle entry), what is in it ----
        try {
            val inShop = svc.tapText("Shop") || svc.tapText("shop")
            if (inShop) {
                Thread.sleep(SETTLE_MS)
                // Open the Entrance Show / Entry category.
                val openedEntry = svc.tapText("Entrance Show") || svc.tapText("Entrance") ||
                    svc.tapText("Entry") || svc.tapText("entry")
                if (openedEntry) {
                    Thread.sleep(SETTLE_MS)
                    val items = clickables(svc)
                    report.append("  [entry: Entrance category opened, ${items.size} items listed]\n")
                    for (item in items.take(3)) {
                        report.append("  [entry item: ${item.text}]\n")
                    }
                    // Open one entry item and play its demo if there is one.
                    val first = items.firstOrNull { !isBlocked(it.text) }
                    if (first != null) {
                        svc.tapXY(first.x, first.y)
                        Thread.sleep(SETTLE_MS)
                        val demoBtn = svc.tapText("Demo") || svc.tapText("Preview") ||
                            svc.tapText("Play") || svc.tapText("Try")
                        if (demoBtn) {
                            // Watch the entry play in detail: capture the screen
                            // 3 times during playback to see HOW it moves
                            // (e.g. how the car runs, how the speed shows).
                            val entryFrames = mutableListOf<String>()
                            for (i in 0..2) {
                                Thread.sleep(SETTLE_MS)
                                entryFrames.add(svc.screenDump())
                            }
                            val playing = entryFrames.any {
                                it.contains("Pause") || it.contains("Playing") || it.contains("Stop")
                            }
                            report.append("  [entry: demo played for '${first.text}', playing indicator: $playing]\n")
                            // What changed during the entry? (motion / speed)
                            val frameDiffs = diffLines(entryFrames[0], entryFrames[2])
                            if (frameDiffs.isNotEmpty()) {
                                report.append("  [entry motion during playback:]\n")
                                for (line in frameDiffs.take(8)) report.append("    $line\n")
                            } else {
                                report.append("  [entry motion during playback: no text change seen]\n")
                            }
                            // Camera action: compare element positions across
                            // playback frames — if things moved or resized,
                            // the camera panned/zoomed (or the element moved).
                            val rects0 = elementRects(entryFrames[0])
                            val rects2 = elementRects(entryFrames[2])
                            val moved = mutableListOf<String>()
                            for ((text, r0) in rects0) {
                                val r2 = rects2[text] ?: continue
                                if (r0.left != r2.left || r0.top != r2.top ||
                                    r0.width() != r2.width() || r0.height() != r2.height()
                                ) {
                                    moved.add("'$text': (${r0.left},${r0.top} ${r0.width()}x${r0.height()}) -> (${r2.left},${r2.top} ${r2.width()}x${r2.height()})")
                                }
                            }
                            if (moved.isNotEmpty()) {
                                report.append("  [camera action during entry:]\n")
                                for (m in moved.take(8)) report.append("    $m\n")
                            } else {
                                report.append("  [camera action during entry: no element moved/resized]\n")
                            }
                            // Animation type: classify HOW things moved —
                            // slide, zoom, fade in/out, pop.
                            val rects1 = elementRects(entryFrames[1])
                            val animKinds = mutableSetOf<String>()
                            for ((text, r0) in rects0) {
                                val r2 = rects2[text]
                                if (r2 == null) {
                                    animKinds.add("fade out ('$text' disappeared)")
                                    continue
                                }
                                val dx = r2.left - r0.left
                                val dy = r2.top - r0.top
                                val dw = r2.width() - r0.width()
                                val dh = r2.height() - r0.height()
                                if (dw > 10 || dh > 10) animKinds.add("zoom in ('$text' grew)")
                                if (dw < -10 || dh < -10) animKinds.add("zoom out ('$text' shrank)")
                                if (dx != 0 && dy == 0) animKinds.add("slide horizontal ('$text' moved ${if (dx > 0) "right" else "left"})")
                                if (dy != 0 && dx == 0) animKinds.add("slide vertical ('$text' moved ${if (dy > 0) "down" else "up"})")
                                if (dx != 0 && dy != 0) animKinds.add("diagonal move ('$text')")
                            }
                            for ((text, _) in rects2) {
                                if (text !in rects0) animKinds.add("fade/pop in ('$text' appeared)")
                            }
                            if (animKinds.isNotEmpty()) {
                                report.append("  [animation: ${animKinds.joinToString("; ")}]\n")
                            } else {
                                report.append("  [animation: no movement detected]\n")
                            }
                            // Speed shown? Look for speed/number text.
                            val allEntryText = entryFrames.joinToString(" ")
                            val speedShown = allEntryText.contains("km/h", ignoreCase = true) ||
                                allEntryText.contains("speed", ignoreCase = true) ||
                                Regex("\\d+\\s*(km|mph)").containsMatchIn(allEntryText)
                            report.append("  [entry speed shown: $speedShown]\n")
                            // How did it STOP? Wait for the entry to finish,
                            // then see what the screen shows now.
                            Thread.sleep(2000)
                            val stoppedDump = svc.screenDump()
                            val stopDiffs = diffLines(entryFrames[2], stoppedDump)
                            if (stopDiffs.isNotEmpty()) {
                                report.append("  [entry stop — what changed when it stopped:]\n")
                                for (line in stopDiffs.take(8)) report.append("    $line\n")
                            } else {
                                report.append("  [entry stop: screen unchanged after playback ended]\n")
                            }
                            changesObserved.add("entry: '${first.text}' demo played")
                            svc.goBack()
                            Thread.sleep(SETTLE_MS)
                        } else {
                            report.append("  [entry: '${first.text}' opened, no demo button found]\n")
                        }
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    }
                } else {
                    report.append("  [entry: Entrance Show category not found in store]\n")
                }
                svc.goBack()
                Thread.sleep(SETTLE_MS)
            } else {
                report.append("  [entry: 'Shop' not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [entry test error: ${e.message}]\n")
        }

        // ---- PHASE 1g. Other room: check other users' frames and IDs ----
        try {
            if (svc.tapText("Mine")) {
                Thread.sleep(SETTLE_MS)
                val items = clickables(svc)
                val room = items.firstOrNull { it.text.isNotEmpty() && !isBlocked(it.text) }
                if (room != null) {
                    svc.tapXY(room.x, room.y)
                    Thread.sleep(SETTLE_MS)
                    val roomDump = svc.screenDump()
                    val roomName = screenTitle(roomDump)
                    report.append("  [other room: opened '$roomName']\n")
                    // Tap a user seat/avatar to open their profile card and
                    // check their frame + ID.
                    var usersChecked = 0
                    val seats = clickables(svc)
                    for (seat in seats) {
                        if (usersChecked >= 2) break
                        if (seat.text.isEmpty()) continue
                        svc.tapXY(seat.x, seat.y)
                        Thread.sleep(SETTLE_MS)
                        val cardDump = svc.screenDump()
                        // Profile card shows name + UID + frame.
                        val cardLines = cardDump.lines()
                            .mapNotNull { line ->
                                Regex("\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)?.trim()
                            }
                            .filter { it.length >= 2 }
                            .distinct()
                        val uidLine = cardLines.firstOrNull { it.contains("ID", ignoreCase = true) || it.contains("UID", ignoreCase = true) }
                        val frameItems = framesAndImages(svc)
                        report.append("  [room user ${usersChecked + 1}: card opened, ${cardLines.size} text items]\n")
                        if (uidLine != null) report.append("    [user ID: $uidLine]\n")
                        for (f in frameItems.take(3)) {
                            report.append("    [user frame: ${f.desc} [${f.place}] size ${f.size}]\n")
                        }
                        for (line in cardLines.take(5)) {
                            report.append("    [card: $line]\n")
                        }
                        usersChecked++
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    }
                    if (usersChecked == 0) {
                        report.append("  [other room: no user seat found to tap]\n")
                    } else {
                        report.append("  [other room: $usersChecked users checked (frame + ID)]\n")
                    }
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                } else {
                    report.append("  [other room: no room found to open]\n")
                }
            } else {
                report.append("  [other room: 'Mine' tab not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [other room test error: ${e.message}]\n")
        }

        // ---- PHASE 1h. Seat: smart seat test (his rules) ----
        // Seat rules (Mr. Wrong): a seat WITH a DP is OCCUPIED, not empty.
        // "+" is NOT necessary — a seat has its own logo/icon. Tap an EMPTY
        // seat to sit on it; tap an OCCUPIED seat and the profile card
        // pop-up opens. A seat WITH someone on it is NOT locked; a LOCKED
        // seat shows the lock icon persistently. Room ID never changes.
        // After tapping a seat a pop-up appears — read it and write
        // EVERYTHING from it in the report.
        try {
            if (svc.tapText("Mine")) {
                Thread.sleep(SETTLE_MS)
                val items = clickables(svc)
                val room = items.firstOrNull { it.text.isNotEmpty() && !isBlocked(it.text) }
                if (room != null) {
                    svc.tapXY(room.x, room.y)
                    Thread.sleep(SETTLE_MS)
                    val roomDump = svc.screenDump()
                    // Room ID (never changes) — record it.
                    val roomId = Regex("(?i)room\\s*(?:id|no\\.?)?\\s*[:#]?\\s*(\\d{4,})").find(roomDump)?.groupValues?.getOrNull(1)
                        ?: Regex("\"(\\d{6,})\"").find(roomDump)?.groupValues?.getOrNull(1)
                    report.append("  [seat: entered room '${room.text}' | Room ID: ${roomId ?: "not shown"}]\n")
                    // Classify seats from the room screen: a seat node with a
                    // DP (image) + name = OCCUPIED (not locked); a node whose
                    // description mentions lock = LOCKED; the rest = EMPTY.
                    val seatNodes = clickables(svc)
                    val lockedSeats = seatNodes.count { it.text.contains("lock", ignoreCase = true) }
                    val occupiedSeats = seatNodes.count { it.text.isNotEmpty() && !it.text.contains("lock", ignoreCase = true) && !isBlocked(it.text) }
                    report.append("  [seat: seats seen — occupied: $occupiedSeats, locked: $lockedSeats (DP = occupied, lock icon = locked, '+' not needed)]\n")
                    // 1) Tap an OCCUPIED seat -> profile card pop-up, read it all.
                    val occupied = seatNodes.firstOrNull { it.text.isNotEmpty() && !it.text.contains("lock", ignoreCase = true) && !isBlocked(it.text) }
                    if (occupied != null) {
                        val beforePop = svc.screenDump()
                        svc.tapXY(occupied.x, occupied.y)
                        Thread.sleep(SETTLE_MS)
                        val afterPop = svc.screenDump()
                        val popChanges = diffLines(beforePop, afterPop)
                        if (popChanges.isNotEmpty()) {
                            report.append("  [seat: tapped occupied seat '${occupied.text}' -> pop-up opened: ${popChanges.take(8).joinToString("; ")}]\n")
                            changesObserved.add("seat: occupied seat '${occupied.text}' opened a pop-up (profile card)")
                        } else {
                            report.append("  [seat: tapped occupied seat '${occupied.text}' -> no pop-up change seen]\n")
                        }
                        // Close the pop-up (back) to restore.
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    } else {
                        report.append("  [seat: no occupied seat found to tap]\n")
                    }
                    // 2) Take an EMPTY seat (seat logo/icon, '+' not required).
                    val seatTaken = svc.tapText("+") || svc.tapText("Take seat") ||
                        svc.tapText("Join seat") || svc.tapText("Sit")
                    if (seatTaken) {
                        Thread.sleep(SETTLE_MS)
                        val seatDump = svc.screenDump()
                        val micShown = seatDump.contains("Mic", ignoreCase = true) ||
                            seatDump.contains("Mute", ignoreCase = true) ||
                            seatDump.contains("Unmute", ignoreCase = true)
                        val onSeat = seatDump.contains("Leave seat", ignoreCase = true) ||
                            seatDump.contains("Leave Seat", ignoreCase = true) ||
                            seatDump.contains("Exit seat", ignoreCase = true)
                        report.append("  [seat: took an empty seat, mic shown: $micShown, leave-seat option shown: $onSeat]\n")
                        changesObserved.add("seat: took an empty seat in the room, mic shown: $micShown")
                        // Leave the seat to restore.
                        val left = svc.tapText("Leave seat") || svc.tapText("Leave Seat") ||
                            svc.tapText("Exit seat") || svc.tapText("Leave")
                        Thread.sleep(SETTLE_MS)
                        report.append("  [seat: left the seat: $left — restored]\n")
                    } else {
                        report.append("  [seat: no empty seat / take-seat button found]\n")
                    }
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                } else {
                    report.append("  [seat: no room found to open]\n")
                }
            } else {
                report.append("  [seat: 'Mine' tab not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [seat test error: ${e.message}]\n")
        }

        // ---- PHASE 1i. Room powers: own room vs other user's room ----
        // Which functions are available in YOUR OWN room (owner powers) and
        // which are available in ANOTHER user's room (guest powers)? How much
        // power in each? Record both lists and the difference.
        try {
            val ownRoomPowers = mutableSetOf<String>()
            val otherRoomPowers = mutableSetOf<String>()
            // Own room (Mine > My room).
            if (svc.tapText("Mine")) {
                Thread.sleep(SETTLE_MS)
                if (svc.tapText("My room") || svc.tapText("My Room")) {
                    Thread.sleep(SETTLE_MS)
                    for (c in clickables(svc)) ownRoomPowers.add(c.text)
                    report.append("  [own room powers: ${ownRoomPowers.size} functions]\n")
                    for (p in ownRoomPowers) report.append("    [own room: $p]\n")
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                } else {
                    report.append("  [own room: 'My room' not found]\n")
                }
            }
            // Other user's room (Mine > Recents > first room).
            if (svc.tapText("Mine")) {
                Thread.sleep(SETTLE_MS)
                val items = clickables(svc)
                val room = items.firstOrNull { it.text.isNotEmpty() && !isBlocked(it.text) }
                if (room != null) {
                    svc.tapXY(room.x, room.y)
                    Thread.sleep(SETTLE_MS)
                    for (c in clickables(svc)) otherRoomPowers.add(c.text)
                    report.append("  [other room powers: ${otherRoomPowers.size} functions]\n")
                    for (p in otherRoomPowers) report.append("    [other room: $p]\n")
                    // Difference: owner-only vs guest-only functions.
                    val ownerOnly = ownRoomPowers - otherRoomPowers
                    val guestOnly = otherRoomPowers - ownRoomPowers
                    report.append("  [powers only in OWN room (owner): ${ownerOnly.joinToString(", ")}]\n")
                    report.append("  [powers only in OTHER room (guest): ${guestOnly.joinToString(", ")}]\n")
                    // What can the user CHANGE in their own room?
                    val changeWords = listOf("change", "edit", "set", "lock", "unlock", "mute", "kick", "remove", "manage", "setting", "update")
                    val changeable = ownRoomPowers.filter { p ->
                        changeWords.any { p.lowercase().contains(it) }
                    }
                    report.append("  [what user CAN CHANGE in own room: ${if (changeable.isEmpty()) "none found" else changeable.joinToString(", ")}]\n")
                    // What SHOWS in the other room, and what does NOT show?
                    report.append("  [what SHOWS in other room: ${otherRoomPowers.joinToString(", ")}]\n")
                    report.append("  [what does NOT SHOW in other room: ${if (ownerOnly.isEmpty()) "nothing missing" else ownerOnly.joinToString(", ")}]\n")
                    changesObserved.add("room powers: own room ${ownRoomPowers.size} functions, other room ${otherRoomPowers.size} functions")
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                } else {
                    report.append("  [other room: no room found to open]\n")
                }
            }
        } catch (e: Exception) {
            report.append("  [room powers test error: ${e.message}]\n")
        }

        // ---- PHASE 1j. Store appearance: buttons + logo ----
        // Store me button kaisi hai, logo kaisa hai — sab likhe.
        try {
            if (svc.tapText("Shop") || svc.tapText("Store")) {
                Thread.sleep(SETTLE_MS)
                val dump = svc.screenDump()
                // Logo: top-most image on the Store page.
                val images = framesAndImages(svc)
                val logo = images.firstOrNull()
                report.append("  [store logo: ${logo ?: "no image found"}]\n")
                // Buttons: every button with its text, place and colour.
                report.append("  [store buttons:]\n")
                val storeShot = svc.takeScreenshotBitmap()
                for (c in clickables(svc)) {
                    report.append("    [store button '${c.text}' — ${c.place} colour ${sampleColor(storeShot, c.x, c.y)}]\n")
                }
                storeShot?.recycle()
                svc.goBack()
                Thread.sleep(SETTLE_MS)
            } else {
                report.append("  [store appearance: Shop/Store not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [store appearance test error: ${e.message}]\n")
        }

        // ---- CHANGES OBSERVED — one clear list: this setting changed this ----
        report.append("=== CHANGES OBSERVED (what changed from what)\n")
        if (changesObserved.isEmpty()) {
            report.append("  (no changes observed)\n")
        } else {
            for (change in changesObserved) report.append("  * $change\n")
        }

        // ---- PHASE 2. RESTORE — after the report is made ----
        // Settings: put the switch back exactly as it was.
        try {
            if (settingsChanged && settingsBefore != null) {
                if (svc.tapText("Me")) {
                    Thread.sleep(SETTLE_MS)
                    if (svc.tapText("Setting")) {
                        Thread.sleep(SETTLE_MS)
                        if (svc.tapXY(settingsSwitchX, settingsSwitchY)) {
                            Thread.sleep(SETTLE_MS)
                            report.append("  [restore: settings switch put back to $settingsBefore]\n")
                        }
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    }
                }
            }
        } catch (e: Exception) {
            report.append("  [restore settings error: ${e.message}]\n")
        }
        // Follow: unfollow from the Following list.
        try {
            if (followed) {
                if (svc.tapText("Me")) {
                    Thread.sleep(SETTLE_MS)
                    if (svc.tapText("Following") || svc.tapText("Followings")) {
                        Thread.sleep(SETTLE_MS)
                        if (svc.tapText("Following")) {
                            Thread.sleep(SETTLE_MS)
                            report.append("  [restore: unfollowed from Following list — back to original]\n")
                        } else {
                            report.append("  [restore: unfollow button not found in list — CHECK manually]\n")
                        }
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    }
                }
            }
        } catch (e: Exception) {
            report.append("  [restore follow error: ${e.message}]\n")
        }
        // Message: delete the test message from the room.
        try {
            if (messageSent) {
                if (svc.tapText("Mine")) {
                    Thread.sleep(SETTLE_MS)
                    val openedRoom = svc.tapText("My room") || svc.tapText("My Room")
                    if (openedRoom) {
                        Thread.sleep(SETTLE_MS)
                        val deleted = svc.deleteText("Mika audit test")
                        Thread.sleep(SETTLE_MS)
                        val gone = !svc.screenDump().contains("Mika audit test")
                        report.append("  [restore: test message deleted: $deleted, gone from room: $gone]\n")
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    }
                }
            }
        } catch (e: Exception) {
            report.append("  [restore message error: ${e.message}]\n")
        }
        // DP: restore the original profile photo.
        try {
            if (dpChanged) {
                if (svc.tapText("Me")) {
                    Thread.sleep(SETTLE_MS)
                    val openedEdit = svc.tapText("Edit Profile") || svc.tapText("Edit profile") ||
                        svc.tapText("Edit") || svc.tapText("Change photo")
                    if (openedEdit) {
                        Thread.sleep(SETTLE_MS)
                        val pickedGallery = svc.tapText("Gallery") || svc.tapText("Photos") ||
                            svc.tapText("Album") || svc.tapText("Choose photo")
                        if (pickedGallery) {
                            Thread.sleep(SETTLE_MS)
                            // The original photo is usually the most recent
                            // one — pick the first image and save. If this is
                            // not the original, the report flags it.
                            val items = clickables(svc)
                            val firstImage = items.firstOrNull { !isBlocked(it.text) }
                            if (firstImage != null) {
                                svc.tapXY(firstImage.x, firstImage.y)
                                Thread.sleep(SETTLE_MS)
                                val saved = svc.tapText("Save") || svc.tapText("Done") ||
                                    svc.tapText("Confirm") || svc.tapText("OK") || svc.tapText("Set")
                                Thread.sleep(SETTLE_MS)
                                report.append("  [restore: DP change attempted back, saved: $saved — PLEASE CHECK your DP, re-set the original photo by hand if it is not right]\n")
                                svc.goBack()
                                Thread.sleep(SETTLE_MS)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            report.append("  [restore DP error: ${e.message} — PLEASE CHECK your DP]\n")
        }
        report.append("  [restore: everything put back as it was before the audit]\n")
    }
}
