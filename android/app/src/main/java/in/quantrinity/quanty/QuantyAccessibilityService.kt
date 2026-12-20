package `in`.quantrinity.quanty

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Quanty Phone Control accessibility service.
 *
 * Clean-room implementation written for Quanty (MIT). Safety is enforced inside the service
 * itself, not only in the plugin layer:
 *
 *  - Fail-closed allowlist: if no packages are allowlisted, or the foreground package is not in
 *    the allowlist, every action (read, gesture, typing, navigation, screenshot) is refused.
 *  - Sensitive-field handoff: any password / OTP / PIN / CAPTCHA / CVV field (node.isPassword or
 *    text/contentDescription/viewId pattern) is scrubbed to "" and triggers HANDOFF_WAITING_USER.
 *    All further commands are paused until the user explicitly calls [resumeAfterHandoff]
 *    (notification action "Done — Resume Agent" or plugin resumeAfterHandoff()).
 *  - Zero password screenshots: screenshots are refused while handoff is active, after a
 *    password field was seen, or when the active window contains a sensitive field.
 *  - Guide Mode ink is drawn in a non-touchable accessibility overlay and cleared on handoff,
 *    ripcord, or disconnect.
 */
class QuantyAccessibilityService : AccessibilityService() {

    data class ScreenshotOutcome(
        val ok: Boolean,
        val base64: String? = null,
        val width: Int = 0,
        val height: Int = 0,
        val bytes: Int = 0,
        val code: String = "",
        val message: String = "",
    )

    companion object {
        private const val TAG = "QuantyA11y"
        const val MAX_SCREEN_NODES = 200
        private const val SCREENSHOT_SCAN_NODES = 250
        private const val ACTION_TAP_MS = 60L

        const val HANDOFF_WAITING_USER = "HANDOFF_WAITING_USER"
        const val HANDOFF_IDLE = "IDLE"
        const val ACTION_HANDOFF_STATE = "in.quantrinity.quanty.HANDOFF_STATE"
        const val ACTION_RESUME_AGENT = "in.quantrinity.quanty.RESUME_AGENT"
        const val ACTION_RIPCORD = "in.quantrinity.quanty.RIPCORD"

        private const val CHANNEL_HANDOFF = "quanty_handoff"
        private const val NOTIFICATION_ID_HANDOFF = 4803

        val SENSITIVE_PATTERN = Regex(
            "password|passcode|otp|verification code|one[- ]?time code|captcha|cvv|card security code|\\bpin\\b",
            RegexOption.IGNORE_CASE,
        )

        @Volatile
        private var instance: QuantyAccessibilityService? = null

        /** Shared fail-closed allowlist; empty means deny everything. */
        @Volatile
        private var allowedPackages: Set<String> = emptySet()

        /** Optional listener (wired by QuantyControlPlugin) to surface handoff state to the WebView. */
        @Volatile
        var handoffEventListener: ((waiting: Boolean, label: String) -> Unit)? = null

        fun isConnected(): Boolean = instance != null

        fun get(): QuantyAccessibilityService? = instance

        fun currentAllowlist(): Set<String> = allowedPackages.toSet()

        fun loadAllowlist(context: Context): Set<String> {
            val stored = QuantySecureStore.prefs(context)
                .getStringSet(QuantySecureStore.KEY_ALLOWED_PACKAGES, emptySet()) ?: emptySet()
            return stored.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }

        fun updateAllowlist(context: Context, packages: Collection<String>) {
            val normalized = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            allowedPackages = normalized
            QuantySecureStore.prefs(context).edit()
                .putStringSet(QuantySecureStore.KEY_ALLOWED_PACKAGES, HashSet(normalized))
                .apply()
        }
    }

    private val nodeLock = Any()
    private var lastNodes: List<AccessibilityNodeInfo> = ArrayList()
    private var lastPackage: String = ""

    private val handoffPaused = AtomicBoolean(false)
    @Volatile
    private var handoffLabel: String = ""
    @Volatile
    private var lastHasPasswordField: Boolean = false
    @Volatile
    private var receiverRegistered: Boolean = false

    private var inkOverlay: QuantyInkOverlay? = null

    private val resumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_RESUME_AGENT) {
                resumeAfterHandoff()
            }
        }
    }

    // -- Lifecycle ------------------------------------------------------------

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        allowedPackages = loadAllowlist(this)
        ensureNotificationChannel()
        registerResumeReceiver()
        serviceInfo?.let { info ->
            info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            info.flags = info.flags or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            info.notificationTimeout = 100
            serviceInfo = info
        }
        Log.i(TAG, "Connected. Allowlist has ${allowedPackages.size} package(s).")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) lastPackage = pkg
    }

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted by the system.")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        clearGuideInk()
        try {
            inkOverlay?.destroy()
        } catch (ignored: Exception) {
        }
        inkOverlay = null
        cancelHandoffNotification()
        unregisterResumeReceiver()
        synchronized(nodeLock) {
            lastNodes = ArrayList()
        }
        Log.i(TAG, "Quanty accessibility service destroyed; guide ink cleared.")
        super.onDestroy()
    }

    private fun registerResumeReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter(ACTION_RESUME_AGENT)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(resumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(resumeReceiver, filter)
            }
            receiverRegistered = true
        } catch (ignored: Exception) {
            receiverRegistered = false
        }
    }

    private fun unregisterResumeReceiver() {
        if (!receiverRegistered) return
        try {
            unregisterReceiver(resumeReceiver)
        } catch (ignored: Exception) {
        }
        receiverRegistered = false
    }

    // -- Allowlist / handoff state -------------------------------------------

    private fun currentPackage(): String {
        val fromRoot = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (ignored: Exception) {
            null
        }
        return if (!fromRoot.isNullOrBlank()) fromRoot else lastPackage
    }

    fun activePackage(): String = currentPackage()

    /**
     * Returns null when [action] is allowed to run, else a refusal code:
     * HANDOFF_WAITING_USER, NO_ALLOWLIST, or PACKAGE_NOT_ALLOWED.
     */
    fun checkActionAllowed(action: String): String? {
        if (handoffPaused.get()) return HANDOFF_WAITING_USER
        if (allowedPackages.isEmpty()) return "NO_ALLOWLIST"
        val pkg = currentPackage()
        if (pkg.isNullOrBlank() || !allowedPackages.contains(pkg)) return "PACKAGE_NOT_ALLOWED"
        return null
    }

    fun isHandoffPaused(): Boolean = handoffPaused.get()

    fun handoffState(): String = if (handoffPaused.get()) HANDOFF_WAITING_USER else HANDOFF_IDLE

    fun handoffReason(): String = handoffLabel

    fun hasPasswordFieldActive(): Boolean = lastHasPasswordField || handoffPaused.get()

    fun enterHandoff(label: String) {
        val clean = label.ifBlank { "sensitive field" }
        val wasPaused = handoffPaused.getAndSet(true)
        handoffLabel = clean
        lastHasPasswordField = true
        synchronized(nodeLock) {
            lastNodes = ArrayList()
        }
        clearGuideInk()
        if (!wasPaused) {
            Log.w(TAG, "Handoff required: $clean. Quanty commands paused until the user resumes.")
            postHandoffNotification(clean)
        }
        broadcastHandoffState(true, clean)
        try {
            handoffEventListener?.invoke(true, clean)
        } catch (ignored: Exception) {
        }
    }

    /** Must be called explicitly by the user (notification action or plugin UI card). */
    fun resumeAfterHandoff() {
        val wasPaused = handoffPaused.getAndSet(false)
        handoffLabel = ""
        lastHasPasswordField = false
        cancelHandoffNotification()
        broadcastHandoffState(false, "")
        if (wasPaused) Log.i(TAG, "Handoff resumed by the user.")
        try {
            handoffEventListener?.invoke(false, "")
        } catch (ignored: Exception) {
        }
    }

    private fun broadcastHandoffState(waiting: Boolean, label: String) {
        try {
            val intent = Intent(ACTION_HANDOFF_STATE)
                .setPackage(packageName)
                .putExtra("waiting", waiting)
                .putExtra("state", if (waiting) HANDOFF_WAITING_USER else HANDOFF_IDLE)
                .putExtra("label", label)
            sendBroadcast(intent)
        } catch (ignored: Exception) {
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_HANDOFF) == null) {
                val channel = NotificationChannel(
                    CHANNEL_HANDOFF,
                    "Quanty handoff",
                    NotificationManager.IMPORTANCE_HIGH,
                )
                channel.description = "Asks you to finish sensitive steps (OTP, PIN, password, CAPTCHA) and resume Quanty"
                nm.createNotificationChannel(channel)
            }
        } catch (ignored: Exception) {
        }
    }

    private fun postHandoffNotification(label: String) {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            ensureNotificationChannel()
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val resumePi = PendingIntent.getBroadcast(
                this,
                NOTIFICATION_ID_HANDOFF,
                Intent(ACTION_RESUME_AGENT).setPackage(packageName),
                flags,
            )
            val openPi = PendingIntent.getActivity(
                this,
                NOTIFICATION_ID_HANDOFF + 1,
                Intent(this, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                ),
                flags,
            )
            val builder = Notification.Builder(this, CHANNEL_HANDOFF)
            val action = Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_lock_lock),
                "Done — Resume Agent",
                resumePi,
            ).build()
            val notification = builder
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentTitle("Quanty needs you")
                .setContentText("Done — Resume Agent · $label")
                .setStyle(
                    Notification.BigTextStyle().bigText(
                        "Quanty paused for your privacy ($label). Finish the step yourself, then tap Done — Resume Agent.",
                    ),
                )
                .setOngoing(true)
                .setAutoCancel(false)
                .setContentIntent(openPi)
                .addAction(action)
                .build()
            nm.notify(NOTIFICATION_ID_HANDOFF, notification)
        } catch (ignored: Exception) {
        }
    }

    private fun cancelHandoffNotification() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_HANDOFF)
        } catch (ignored: Exception) {
        }
    }

    // -- Sensitive detection --------------------------------------------------

    private fun matchesSensitive(value: String?): Boolean {
        val candidate = value?.trim().orEmpty()
        if (candidate.isEmpty()) return false
        return SENSITIVE_PATTERN.containsMatchIn(candidate)
    }

    private fun isSensitiveNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        return matchesSensitive(node.text?.toString()) ||
            matchesSensitive(node.contentDescription?.toString()) ||
            matchesSensitive(node.viewIdResourceName)
    }

    private fun sensitiveLabelFor(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return "password field"
        val haystack = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.viewIdResourceName,
        ).joinToString(" ").trim().lowercase()
        return when {
            haystack.contains("captcha") -> "captcha challenge"
            haystack.contains("otp") ||
                haystack.contains("verification code") ||
                haystack.contains("one-time code") ||
                haystack.contains("one time code") -> "one-time code field"
            haystack.contains("password") || haystack.contains("passcode") -> "password field"
            haystack.contains("cvv") || haystack.contains("card security code") -> "card security code field"
            Regex("\\bpin\\b").containsMatchIn(haystack) -> "PIN field"
            else -> "sensitive field"
        }
    }

    // -- Accessibility tree read (scrubbed) ----------------------------------

    /**
     * Snapshot the active window's accessibility tree. Node ids are positional ("n0", "n1", ...)
     * and stay valid until the next readScreen()/handoff. Sensitive nodes are scrubbed and put
     * the service into HANDOFF_WAITING_USER; a paused service refuses to read further.
     */
    fun readScreen(maxNodes: Int = 120): JSONObject {
        val capturedAt = System.currentTimeMillis()
        val refusal = checkActionAllowed("readScreen")
        if (refusal != null) {
            return JSONObject().apply {
                put("package", currentPackage())
                put("capturedAt", capturedAt)
                put("nodeCount", 0)
                put("truncated", false)
                put("hasPasswordField", hasPasswordFieldActive())
                put("nodes", JSONArray())
                put("refused", refusal)
                put("handoff", handoffJson())
            }
        }
        val cap = maxNodes.coerceIn(1, MAX_SCREEN_NODES)
        val root: AccessibilityNodeInfo? = rootInActiveWindow
        val collected = ArrayList<AccessibilityNodeInfo>()
        val nodesJson = JSONArray()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val seenKeys = HashSet<String>()
        var truncated = false
        var hasPasswordField = false
        var stopForHandoff = false

        if (root != null) queue.add(root)

        while (queue.isNotEmpty() && !stopForHandoff) {
            if (collected.size >= cap) {
                truncated = true
                break
            }
            val node = queue.removeFirst()
            val bounds = Rect()
            try {
                node.getBoundsInScreen(bounds)
            } catch (ignored: Exception) {
                continue
            }
            val sensitive = isSensitiveNode(node)
            val rawText = node.text?.toString() ?: ""
            val rawDesc = node.contentDescription?.toString() ?: ""
            val rawViewId = node.viewIdResourceName ?: ""
            val key = if (sensitive) {
                "${node.windowId}|redacted|${bounds.toShortString()}|${node.className}"
            } else {
                "${node.windowId}|$rawViewId|${bounds.toShortString()}|$rawText|$rawDesc|${node.className}"
            }
            if (seenKeys.add(key)) {
                val id = "n" + collected.size
                collected.add(node)
                val item = JSONObject()
                item.put("id", id)
                if (sensitive) {
                    hasPasswordField = true
                    lastHasPasswordField = true
                    item.put("text", "")
                    item.put("desc", "")
                    item.put("className", node.className?.toString() ?: "")
                    item.put("viewId", "redacted-sensitive")
                    item.put("bounds", boundsJson(bounds))
                    item.put("clickable", node.isClickable)
                    item.put("editable", node.isEditable)
                    item.put("scrollable", node.isScrollable)
                    item.put("password", true)
                    item.put("sensitive", true)
                    item.put("enabled", node.isEnabled)
                    item.put("visible", node.isVisibleToUser)
                } else {
                    item.put("text", rawText)
                    item.put("desc", rawDesc)
                    item.put("className", node.className?.toString() ?: "")
                    item.put("viewId", rawViewId)
                    item.put("bounds", boundsJson(bounds))
                    item.put("clickable", node.isClickable)
                    item.put("editable", node.isEditable)
                    item.put("scrollable", node.isScrollable)
                    item.put("password", node.isPassword)
                    item.put("sensitive", false)
                    item.put("enabled", node.isEnabled)
                    item.put("visible", node.isVisibleToUser)
                }
                nodesJson.put(item)
                if (sensitive) {
                    val label = sensitiveLabelFor(node)
                    enterHandoff(label)
                    stopForHandoff = true
                }
            }
            if (!stopForHandoff) {
                for (i in 0 until node.childCount) {
                    try {
                        node.getChild(i)?.let { queue.add(it) }
                    } catch (ignored: Exception) {
                    }
                }
            }
        }

        synchronized(nodeLock) {
            lastNodes = if (handoffPaused.get()) ArrayList() else collected
        }
        val pkg = root?.packageName?.toString() ?: lastPackage
        if (pkg.isNotBlank()) lastPackage = pkg
        if (hasPasswordField) lastHasPasswordField = true

        return JSONObject().apply {
            put("package", pkg)
            put("capturedAt", capturedAt)
            put("nodeCount", collected.size)
            put("truncated", truncated)
            put("hasPasswordField", hasPasswordField || hasPasswordFieldActive())
            put("nodes", nodesJson)
            put("handoff", handoffJson())
        }
    }

    private fun boundsJson(bounds: Rect): JSONObject = JSONObject().apply {
        put("x", bounds.left)
        put("y", bounds.top)
        put("width", bounds.width())
        put("height", bounds.height())
        put("centerX", bounds.centerX())
        put("centerY", bounds.centerY())
    }

    private fun handoffJson(): JSONObject = JSONObject().apply {
        put("required", handoffPaused.get())
        put("waiting", handoffPaused.get())
        put("state", handoffState())
        put("label", handoffLabel)
    }

    // -- Node actions ---------------------------------------------------------

    fun nodeId(nodeId: String): Boolean = parseIndex(nodeId) != null

    private fun parseIndex(nodeId: String): Int? {
        if (!nodeId.startsWith("n")) return null
        return nodeId.substring(1).toIntOrNull()
    }

    private fun nodeFor(nodeId: String): AccessibilityNodeInfo? {
        val index = parseIndex(nodeId) ?: return null
        synchronized(nodeLock) {
            if (index < 0 || index >= lastNodes.size) return null
            return lastNodes[index]
        }
    }

    fun clickNode(nodeId: String): Boolean {
        if (checkActionAllowed("clickNode") != null) return false
        val node = nodeFor(nodeId) ?: return false
        if (isSensitiveNode(node)) {
            enterHandoff(sensitiveLabelFor(node))
            return false
        }
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        var parent = node.parent
        while (parent != null) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            parent = parent.parent
        }
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) {
            return tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        return false
    }

    fun setTextOnNode(nodeId: String, text: String): Boolean {
        if (checkActionAllowed("typeText") != null) return false
        val node = nodeFor(nodeId) ?: return false
        if (isSensitiveNode(node)) {
            enterHandoff(sensitiveLabelFor(node))
            return false
        }
        if (!node.isEditable) return false
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // -- Gestures & global navigation ----------------------------------------

    fun tap(x: Float, y: Float): Boolean {
        if (checkActionAllowed("tap") != null) return false
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, ACTION_TAP_MS)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        if (checkActionAllowed("swipe") != null) return false
        val duration = durationMs.coerceIn(50L, 3000L)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun pressBack(): Boolean {
        if (checkActionAllowed("pressBack") != null) return false
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun pressHome(): Boolean {
        if (checkActionAllowed("pressHome") != null) return false
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    fun pressRecents(): Boolean {
        if (checkActionAllowed("pressRecents") != null) return false
        return performGlobalAction(GLOBAL_ACTION_RECENTS)
    }

    fun pressNotifications(): Boolean {
        if (checkActionAllowed("pressNotifications") != null) return false
        return performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    }

    // -- Screenshot (API 30+, zero password screenshots) ---------------------

    private fun containsSensitiveNode(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < SCREENSHOT_SCAN_NODES) {
            val node = queue.removeFirst()
            visited += 1
            if (isSensitiveNode(node)) return true
            for (i in 0 until node.childCount) {
                try {
                    node.getChild(i)?.let { queue.add(it) }
                } catch (ignored: Exception) {
                }
            }
        }
        return false
    }

    /**
     * Capture the active display via AccessibilityService.takeScreenshot (API 30+), downsized
     * and JPEG-encoded for vision grounding. Refuses while handoff is active, while a password
     * field is flagged, or when the active window contains a password/OTP/PIN/CAPTCHA/CVV node.
     */
    fun takeScreenshotSafe(maxDim: Int, executor: Executor, callback: (ScreenshotOutcome) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            callback(
                ScreenshotOutcome(
                    ok = false,
                    code = "SCREENSHOT_UNSUPPORTED",
                    message = "Screenshot capture requires Android 11 (API 30) or newer",
                ),
            )
            return
        }
        val refusal = checkActionAllowed("takeScreenshot")
        if (refusal != null) {
            callback(ScreenshotOutcome(ok = false, code = refusal, message = "Screenshot refused: $refusal"))
            return
        }
        if (handoffPaused.get() || lastHasPasswordField) {
            if (!handoffPaused.get()) enterHandoff("password field")
            callback(
                ScreenshotOutcome(
                    ok = false,
                    code = HANDOFF_WAITING_USER,
                    message = "Screenshot refused while sensitive-field handoff is active",
                ),
            )
            return
        }
        val root = try {
            rootInActiveWindow
        } catch (ignored: Exception) {
            null
        }
        if (root == null) {
            callback(
                ScreenshotOutcome(
                    ok = false,
                    code = "SCREENSHOT_FAILED",
                    message = "Unable to inspect the active window; screenshot refused",
                ),
            )
            return
        }
        if (containsSensitiveNode(root)) {
            enterHandoff("sensitive screen")
            callback(
                ScreenshotOutcome(
                    ok = false,
                    code = HANDOFF_WAITING_USER,
                    message = "Screenshot refused: password/OTP/PIN/CAPTCHA field detected",
                ),
            )
            return
        }
        val clampedMax = maxDim.coerceIn(256, 1600)
        try {
            super.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hardwareBitmap == null) {
                                callback(
                                    ScreenshotOutcome(
                                        ok = false,
                                        code = "SCREENSHOT_FAILED",
                                        message = "Could not map the screenshot buffer",
                                    ),
                                )
                                return
                            }
                            val software = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                ?: hardwareBitmap
                            val width = software.width
                            val height = software.height
                            val scale = minOf(1f, clampedMax.toFloat() / maxOf(width, height).toFloat())
                            val outW = maxOf(1, (width * scale).toInt())
                            val outH = maxOf(1, (height * scale).toInt())
                            val scaled = if (scale < 1f) {
                                Bitmap.createScaledBitmap(software, outW, outH, true)
                            } else {
                                software
                            }
                            val baos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                            val bytes = baos.toByteArray()
                            if (bytes.isEmpty()) {
                                callback(
                                    ScreenshotOutcome(
                                        ok = false,
                                        code = "SCREENSHOT_FAILED",
                                        message = "Screenshot encoding produced no data",
                                    ),
                                )
                                return
                            }
                            val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
                            callback(
                                ScreenshotOutcome(
                                    ok = true,
                                    base64 = encoded,
                                    width = scaled.width,
                                    height = scaled.height,
                                    bytes = bytes.size,
                                ),
                            )
                            if (scaled !== software) scaled.recycle()
                            if (software !== hardwareBitmap) {
                                try {
                                    software.recycle()
                                } catch (ignored: Exception) {
                                }
                            }
                        } catch (e: Exception) {
                            callback(
                                ScreenshotOutcome(
                                    ok = false,
                                    code = "SCREENSHOT_FAILED",
                                    message = e.message ?: "Screenshot conversion failed",
                                ),
                            )
                        } finally {
                            try {
                                buffer.close()
                            } catch (ignored: Exception) {
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        callback(
                            ScreenshotOutcome(
                                ok = false,
                                code = "SCREENSHOT_FAILED",
                                message = "Accessibility screenshot failed (errorCode=$errorCode)",
                            ),
                        )
                    }
                },
            )
        } catch (e: Exception) {
            callback(
                ScreenshotOutcome(
                    ok = false,
                    code = "SCREENSHOT_FAILED",
                    message = e.message ?: "Screenshot request failed",
                ),
            )
        }
    }

    // -- Guide Mode ink overlay ----------------------------------------------

    fun drawGuideInk(steps: JSONArray): Boolean {
        if (handoffPaused.get()) {
            clearGuideInk()
            return false
        }
        return try {
            val overlay = inkOverlay ?: QuantyInkOverlay(this).also { created ->
                created.onRipcord = {
                    clearGuideInk()
                    try {
                        sendBroadcast(Intent(ACTION_RIPCORD).setPackage(packageName))
                    } catch (ignored: Exception) {
                    }
                }
                inkOverlay = created
            }
            overlay.draw(steps)
        } catch (ignored: Exception) {
            false
        }
    }

    fun clearGuideInk() {
        try {
            inkOverlay?.clear()
        } catch (ignored: Exception) {
        }
    }
}
