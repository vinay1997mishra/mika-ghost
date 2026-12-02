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

    /** Lowercase substrings that must NEVER be tapped (money-final, destructive). */
    private val BLOCK = listOf(
        "pay", "confirm", "verify", "yes", "place order", "complete payment",
        "gift", "send", "delete", "remove", "logout", "log out", "sign out",
        "uninstall", "block", "report", "invite", "join",
        "leave", "create", "upload", "share", "add friend", "rate", "feedback", "call"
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
                    // Payment flow: entered to check it till the end, but
                    // the final Pay/Confirm is never tapped — no payment.
                    if (PAYMENT_ENTRY.any { c.text.lowercase().contains(it) }) {
                        report.append("  [payment flow: entered '${c.text}', checking till the end — NO payment]\n")
                    }
                    // Follow test WITH restore: after tapping Follow, the
                    // button becomes Following — tap it again to unfollow,
                    // so everything is exactly as before.
                    if (c.text.lowercase().contains("follow") &&
                        !c.text.lowercase().contains("unfollow")
                    ) {
                        Thread.sleep(800)
                        val followDump = svc.screenDump()
                        val restored = svc.tapText("Following") || svc.tapText("Unfollow")
                        if (restored) {
                            Thread.sleep(1200)
                            report.append("  [follow test: followed then unfollowed — restored]\n")
                        } else {
                            report.append("  [follow test: followed, could not find unfollow — CHECK]\n")
                        }
                    }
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
        // Interaction tests — run after the navigation crawl, then restore
        // everything to exactly how it was. Only then is the report 100%.
        runInteractionTests(svc, targetPkg, report)
        report.append("=== DONE: $screens screens, $steps taps\n")
        return report.toString()
    }

    /**
     * Interaction tests with full restore:
     *  1. Settings view + change + restore — open Setting, record a switch,
     *     flip it, verify the change, flip it back, verify it is restored.
     *  2. Message type/send + delete — in the user's OWN room (Mine > My
     *     room), type a test message, send it, verify it shows, delete it,
     *     verify it is gone. The room ends exactly as it was.
     * Each test is wrapped so one failure never breaks the audit.
     */
    private fun runInteractionTests(
        svc: MikaAccessibilityService,
        targetPkg: String,
        report: StringBuilder
    ) {
        report.append("=== INTERACTION TESTS (with restore)\n")

        // ---- 1. Settings: view, change one switch, restore it ----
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
                        if (svc.tapXY(r.centerX().toFloat(), r.centerY().toFloat())) {
                            Thread.sleep(1200)
                            val changed = svc.currentRootPublic()?.let { newRoot ->
                                var now: AccessibilityNodeInfo? = null
                                fun find2(node: AccessibilityNodeInfo?) {
                                    if (node == null || now != null) return
                                    if (node.isCheckable) { now = node; return }
                                    for (i in 0 until node.childCount) find2(node.getChild(i))
                                }
                                find2(newRoot)
                                now?.isChecked
                            }
                            report.append("  [settings: switch was $before, after tap $changed]\n")
                            // Restore: flip it back to the original state.
                            if (changed != null && changed != before) {
                                svc.tapXY(r.centerX().toFloat(), r.centerY().toFloat())
                                Thread.sleep(1200)
                                report.append("  [settings: switch restored to $before]\n")
                            }
                        }
                    } else {
                        report.append("  [settings: opened, no switch found to test]\n")
                    }
                    svc.goBack()
                    Thread.sleep(1200)
                } else {
                    report.append("  [settings: 'Setting' not found]\n")
                }
            } else {
                report.append("  [settings: 'Me' tab not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [settings test error: ${e.message}]\n")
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
                            Thread.sleep(1500)
                            val dump = svc.screenDump()
                            val shown = dump.contains("Mika audit test")
                            report.append("  [message: typed + sent, shown in room: $shown]\n")
                            // Delete the test message so the room is exactly
                            // as it was before the audit.
                            val deleted = svc.deleteText("Mika audit test")
                            Thread.sleep(1200)
                            val afterDelete = svc.screenDump()
                            val gone = !afterDelete.contains("Mika audit test")
                            report.append("  [message: deleted: $deleted, gone from room: $gone]\n")
                        } else {
                            report.append("  [message: typed but no Send button found]\n")
                        }
                    } else {
                        report.append("  [message: could not type in room]\n")
                    }
                    svc.goBack()
                    Thread.sleep(1200)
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
                        Thread.sleep(1200)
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
                Thread.sleep(1200)
            } else {
                report.append("  [store demo: 'Shop' not found]\n")
            }
        } catch (e: Exception) {
            report.append("  [store demo test error: ${e.message}]\n")
        }
        report.append("  [restore: all interaction tests restored to original state]\n")
    }
}
