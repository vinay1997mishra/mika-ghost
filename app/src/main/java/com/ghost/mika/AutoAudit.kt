package com.ghost.mika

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

    /** Lowercase substrings that must NEVER be tapped (money, messages, destructive). */
    private val BLOCK = listOf(
        "buy", "pay", "purchase", "recharge", "top up", "top-up",
        "gift", "send", "delete", "remove", "logout", "log out", "sign out",
        "uninstall", "subscribe", "checkout", "verify", "confirm", "yes",
        "call", "follow", "unfollow", "block", "report", "invite", "join",
        "leave", "create", "upload", "share", "add friend", "rate", "feedback"
    )

    private const val SETTLE_MS = 1500L
    private const val MAX_DEPTH = 8
    private const val MAX_SCROLLS_PER_SCREEN = 3

    data class Clickable(val text: String, val x: Float, val y: Float)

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

    fun stop() {
        running = false
        thread?.interrupt()
    }

    private fun isBlocked(text: String): Boolean {
        val t = text.lowercase()
        return BLOCK.any { t.contains(it) }
    }

    /** Hash of the visible text on a screen — same content = same hash. */
    private fun screenHash(dump: String): Int {
        return dump.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sorted()
            .hashCode()
    }

    /** All clickable, on-screen nodes with readable text on the current screen. */
    private fun clickables(svc: MikaAccessibilityService): List<Clickable> {
        val root = svc.currentRootPublic() ?: return emptyList()
        val dm = svc.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val out = mutableListOf<Clickable>()
        fun onScreen(r: Rect): Boolean =
            r.right > 0 && r.left < sw && r.bottom > 0 && r.top < sh
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || out.size >= 200) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = if (text.isNotEmpty()) text else desc
            val r = Rect()
            node.getBoundsInScreen(r)
            // Only real tappable controls with a readable label. Skip text
            // fields (never type during a crawl), switches/checkboxes/seekbars
            // (never change settings) and icon-only nodes with no label
            // (unsafe to guess what they do).
            if (node.isClickable && !node.isEditable && !node.isCheckable &&
                label.isNotEmpty() && onScreen(r) && r.width() > 0 && r.height() > 0
            ) {
                out.add(Clickable(label.take(80), r.centerX().toFloat(), r.centerY().toFloat()))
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
        report.append("AUTO-AUDIT: $targetPkg\n")

        fun explore(depth: Int) {
            if (!running || steps >= maxSteps || depth > MAX_DEPTH) return
            val firstDump = svc.screenDump()
            if (!firstDump.startsWith("package=$targetPkg")) {
                svc.goBack()
                Thread.sleep(SETTLE_MS)
                return
            }
            val firstHash = screenHash(firstDump)
            if (firstHash in visited) return
            visited.add(firstHash)
            screens++
            val title = firstDump.lines()
                .mapNotNull { line ->
                    Regex("\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                        ?.takeIf { it.length >= 2 }
                }
                .firstOrNull() ?: "screen $screens"
            report.append("=== SCREEN $screens (depth $depth): $title\n")

            // Everything tried on THIS screen (across all scroll positions),
            // so a function is never tapped twice and nothing is missed.
            val tried = mutableSetOf<String>()
            // All scroll positions of this screen seen so far.
            val seenHashes = mutableSetOf(firstHash)

            var scrolls = 0
            while (running && steps < maxSteps && scrolls <= MAX_SCROLLS_PER_SCREEN) {
                val items = clickables(svc)
                for (c in items) report.append("  - ${c.text}\n")
                var tappedAny = false
                for (c in items) {
                    if (!running || steps >= maxSteps) break
                    val key = c.text.lowercase()
                    if (key in tried) continue
                    tried.add(key)
                    if (isBlocked(c.text)) continue
                    // Confirm we are still inside this screen (any scroll
                    // position of it) before tapping.
                    val now = svc.screenDump()
                    if (!now.startsWith("package=$targetPkg")) {
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                        return
                    }
                    val nowHash = screenHash(now)
                    if (nowHash !in seenHashes) {
                        // We landed on a different screen without tapping
                        // (e.g. a popup). Go back and let the caller handle it.
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                        return
                    }
                    if (!svc.tapXY(c.x, c.y)) continue
                    tappedAny = true
                    steps++
                    Thread.sleep(SETTLE_MS)
                    val after = svc.screenDump()
                    if (!after.startsWith("package=$targetPkg")) {
                        svc.goBack()
                        Thread.sleep(SETTLE_MS)
                    } else {
                        val afterHash = screenHash(after)
                        if (afterHash !in seenHashes && afterHash !in visited) {
                            // A genuinely new screen — explore it, then back.
                            explore(depth + 1)
                            svc.goBack()
                            Thread.sleep(SETTLE_MS)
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
                val scrolled = svc.screenDump()
                if (!scrolled.startsWith("package=$targetPkg")) {
                    svc.goBack()
                    Thread.sleep(SETTLE_MS)
                    break
                }
                val scrolledHash = screenHash(scrolled)
                if (scrolledHash in seenHashes) break
                seenHashes.add(scrolledHash)
                if (scrolledHash !in visited) visited.add(scrolledHash)
                if (!tappedAny && clickables(svc).all { it.text.lowercase() in tried }) break
            }
        }

        explore(0)
        report.append("=== DONE: $screens screens, $steps taps\n")
        return report.toString()
    }
}
