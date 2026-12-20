package `in`.quantrinity.quanty

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Background relay worker for paired Quanty devices.
 *
 * Polls POST /api/plugins/quanty-phone-control/devices/{device_id}/pending with the Keystore-stored
 * device token (X-Quanty-Device-Token header), executes each claimed command through the
 * AccessibilityService (which enforces the fail-closed allowlist + OTP/password handoff) and posts
 * the result to .../results/{request_id}. Offline/HTTP failures return false so JobScheduler can
 * retry with backoff; the periodic job retries every 15 minutes.
 */
object QuantyRelayWorker {
    const val PLUGIN_PATH = "/api/plugins/quanty-phone-control"
    const val HEADER_TOKEN = "X-Quanty-Device-Token"

    private data class HttpResult(val code: Int, val body: String)

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun error(code: String, message: String = code): JSONObject =
        JSONObject().apply {
            put("ok", false)
            put("error", code)
            put("message", message)
        }

    private fun ok(): JSONObject = JSONObject().put("ok", true)

    private fun httpJson(method: String, url: String, token: String, body: String?): HttpResult? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 12000
                readTimeout = 15000
                setRequestProperty("Accept", "application/json")
                setRequestProperty(HEADER_TOKEN, token)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()
            HttpResult(code, text)
        } catch (ignored: Exception) {
            null
        }
    }

    /** One polling pass. Returns false on transient network/server failures (retry). */
    fun runOnce(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = QuantySecureStore.prefs(app)
        val baseUrl = (prefs.getString(QuantySecureStore.KEY_BASE_URL, "") ?: "").trimEnd('/')
        val deviceId = prefs.getString(QuantySecureStore.KEY_DEVICE_ID, "") ?: ""
        val token = QuantySecureStore.readDeviceToken(app)
        if (baseUrl.isEmpty() || deviceId.isEmpty() || token.isEmpty()) return true

        val pendingUrl = "$baseUrl$PLUGIN_PATH/devices/${enc(deviceId)}/pending"
        val pending = httpJson("POST", pendingUrl, token, "{}") ?: return false
        if (pending.code == 401 || pending.code == 403) return true
        if (pending.code !in 200..299) return false
        val requests = try {
            JSONObject(pending.body).optJSONArray("requests")
        } catch (ignored: Exception) {
            null
        } ?: return true

        for (i in 0 until requests.length()) {
            val req = requests.optJSONObject(i) ?: continue
            val requestId = req.optString("request_id", "")
            if (requestId.isBlank()) continue
            val tool = req.optString("tool", "")
            val payload = req.optJSONObject("payload") ?: JSONObject()
            val result = try {
                execute(app, tool, payload)
            } catch (e: Exception) {
                error("EXECUTION_FAILED", e.message ?: "Command execution failed")
            }
            val resultUrl = "$baseUrl$PLUGIN_PATH/devices/${enc(deviceId)}/results/${enc(requestId)}"
            val postBody = JSONObject().put("result", result).toString()
            val post = httpJson("POST", resultUrl, token, postBody) ?: return false
            if (post.code !in 200..299) {
                if (post.code == 401 || post.code == 403) return true
                return false
            }
        }
        return true
    }

    private fun execute(app: Context, tool: String, payload: JSONObject): JSONObject {
        return when (tool) {
            "phone_list_apps" -> listApps(app, payload.optBoolean("includeSystem", false))
            "phone_open_app" -> openApp(app, payload.optString("packageName", payload.optString("package", "")))
            "phone_read_screen" -> readScreen(payload)
            "phone_click_node" -> clickNode(payload)
            "phone_type_text" -> typeText(app, payload)
            "phone_open_url" -> openUrl(app, payload)
            "phone_share" -> share(app, payload)
            "phone_tap" -> tap(payload)
            "phone_swipe" -> swipe(payload)
            "phone_screenshot" -> screenshot(payload)
            "phone_draw_guide_ink" -> drawGuideInk(payload)
            "phone_clear_guide_ink" -> {
                QuantyAccessibilityService.get()?.clearGuideInk()
                ok()
            }
            "phone_press_back" -> pressGlobal("pressBack") { it.pressBack() }
            "phone_press_home" -> pressGlobal("pressHome") { it.pressHome() }
            "phone_press_recents" -> pressGlobal("pressRecents") { it.pressRecents() }
            else -> error("UNSUPPORTED_TOOL", "Unsupported command '$tool'")
        }
    }

    private fun serviceRefusal(service: QuantyAccessibilityService, action: String): JSONObject? {
        val refusal = service.checkActionAllowed(action)
        if (refusal != null) return error(refusal, "Refused by device policy: $refusal")
        return null
    }

    private fun serviceError(service: QuantyAccessibilityService, fallbackCode: String, fallbackMessage: String): JSONObject {
        return if (service.isHandoffPaused()) {
            error(
                QuantyAccessibilityService.HANDOFF_WAITING_USER,
                "Quanty paused for a sensitive-field handoff; finish the step and resume on the device.",
            )
        } else {
            error(fallbackCode, fallbackMessage)
        }
    }

    private fun listApps(app: Context, includeSystem: Boolean): JSONObject {
        return try {
            val pm = app.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(intent, 0)
            val seen = HashSet<String>()
            val apps = ArrayList<Pair<String, JSONObject>>()
            for (ri in resolved) {
                val pkg = ri.activityInfo.applicationInfo.packageName
                if (pkg == app.packageName || seen.contains(pkg)) continue
                val isSystem = (ri.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!includeSystem && isSystem) continue
                seen.add(pkg)
                val label = try {
                    ri.loadLabel(pm).toString()
                } catch (ignored: Exception) {
                    pkg
                }
                val obj = JSONObject()
                    .put("packageName", pkg)
                    .put("label", label)
                    .put("system", isSystem)
                apps.add(Pair(label.lowercase(Locale.US), obj))
            }
            apps.sortBy { it.first }
            val arr = JSONArray()
            apps.forEach { arr.put(it.second) }
            JSONObject().apply {
                put("ok", true)
                put("apps", arr)
                put("count", arr.length())
            }
        } catch (e: Exception) {
            error("LIST_APPS_FAILED", e.message ?: "listApps failed")
        }
    }

    private fun openApp(app: Context, packageName: String): JSONObject {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return error("INVALID_ARGUMENT", "packageName is required")
        val allowed = (QuantySecureStore.prefs(app)
            .getStringSet(QuantySecureStore.KEY_ALLOWED_PACKAGES, emptySet()) ?: emptySet())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (allowed.isEmpty() || !allowed.contains(pkg)) {
            return error("PACKAGE_NOT_ALLOWED", "Package $pkg is not in the paired allowlist")
        }
        val launch = app.packageManager.getLaunchIntentForPackage(pkg)
            ?: return error("APP_NOT_FOUND", "No launchable activity for package $pkg")
        return try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(launch)
            JSONObject().apply {
                put("ok", true)
                put("opened", true)
                put("packageName", pkg)
            }
        } catch (e: Exception) {
            error("OPEN_APP_FAILED", e.message ?: "Could not open app")
        }
    }

    private fun readScreen(payload: JSONObject): JSONObject {
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        serviceRefusal(service, "readScreen")?.let { return it }
        val screen = onMain { service.readScreen(payload.optInt("maxNodes", 120)) }
            ?: return error("SCREEN_READ_FAILED", "readScreen failed")
        val refused = screen.optString("refused", "")
        if (refused.isNotEmpty()) return error(refused, "readScreen refused: $refused")
        return JSONObject(screen.toString()).apply { put("ok", true) }
    }

    private fun clickNode(payload: JSONObject): JSONObject {
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        serviceRefusal(service, "clickNode")?.let { return it }
        val nodeId = payload.optString("nodeId", "")
        if (nodeId.isBlank()) return error("INVALID_ARGUMENT", "nodeId is required")
        val executed = onMain { service.clickNode(nodeId) } ?: false
        return if (executed) ok() else serviceError(service, "CLICK_FAILED", "Node $nodeId could not be clicked")
    }

    private fun typeText(app: Context, payload: JSONObject): JSONObject {
        val nodeId = payload.optString("nodeId", "")
        val text = payload.optString("text", "")
        if (nodeId.isBlank()) return error("INVALID_ARGUMENT", "nodeId is required")
        val target = QuantyTicketVerifier.computeTarget("phone_type_text", nodeId = nodeId, text = text)
        val verification = QuantyTicketVerifier.verify(
            app,
            "phone_type_text",
            target,
            payload.optString("approvalTicket", ""),
        )
        if (!verification.ok) return error(verification.code, verification.message)
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        serviceRefusal(service, "typeText")?.let { return it }
        val executed = onMain { service.setTextOnNode(nodeId, text) } ?: false
        return if (executed) {
            JSONObject().put("ok", true)
        } else {
            serviceError(service, "TYPE_FAILED", "Node $nodeId is not an editable non-sensitive field")
        }
    }

    private fun openUrl(app: Context, payload: JSONObject): JSONObject {
        val url = payload.optString("url", "").trim()
        if (url.isEmpty()) return error("INVALID_ARGUMENT", "url is required")
        val uri = Uri.parse(url)
        if (uri.scheme != "https" && uri.scheme != "http") {
            return error("INVALID_URL", "Only http/https URLs are allowed")
        }
        val target = QuantyTicketVerifier.computeTarget("phone_open_url", url = url)
        val verification = QuantyTicketVerifier.verify(
            app,
            "phone_open_url",
            target,
            payload.optString("approvalTicket", ""),
        )
        if (!verification.ok) return error(verification.code, verification.message)
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            app.startActivity(intent)
            JSONObject().apply {
                put("ok", true)
                put("opened", true)
                put("host", uri.host ?: "")
            }
        } catch (e: Exception) {
            error("OPEN_URL_FAILED", e.message ?: "Could not open URL")
        }
    }

    private fun share(app: Context, payload: JSONObject): JSONObject {
        val text = payload.optString("text", "")
        if (text.isBlank()) return error("INVALID_ARGUMENT", "text is required")
        val target = QuantyTicketVerifier.computeTarget("phone_share", text = text)
        val verification = QuantyTicketVerifier.verify(
            app,
            "phone_share",
            target,
            payload.optString("approvalTicket", ""),
        )
        if (!verification.ok) return error(verification.code, verification.message)
        return try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(send, payload.optString("title", "Share with Quanty")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(chooser)
            JSONObject().put("ok", true).put("opened", true)
        } catch (e: Exception) {
            error("SHARE_FAILED", e.message ?: "Could not open share sheet")
        }
    }

    private fun tap(payload: JSONObject): JSONObject {
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        serviceRefusal(service, "tap")?.let { return it }
        val x = payload.optDouble("x", Double.NaN)
        val y = payload.optDouble("y", Double.NaN)
        if (x.isNaN() || y.isNaN()) return error("INVALID_ARGUMENT", "x and y are required")
        val executed = onMain { service.tap(x.toFloat(), y.toFloat()) } ?: false
        return if (executed) ok() else serviceError(service, "GESTURE_FAILED", "Tap gesture was not dispatched")
    }

    private fun swipe(payload: JSONObject): JSONObject {
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        serviceRefusal(service, "swipe")?.let { return it }
        val x1 = payload.optDouble("x1", Double.NaN)
        val y1 = payload.optDouble("y1", Double.NaN)
        val x2 = payload.optDouble("x2", Double.NaN)
        val y2 = payload.optDouble("y2", Double.NaN)
        if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
            return error("INVALID_ARGUMENT", "x1, y1, x2, y2 are required")
        }
        val duration = payload.optLong("durationMs", 250L)
        val executed = onMain { service.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), duration) } ?: false
        return if (executed) ok() else serviceError(service, "GESTURE_FAILED", "Swipe gesture was not dispatched")
    }

    private fun pressGlobal(action: String, op: (QuantyAccessibilityService) -> Boolean): JSONObject {
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        serviceRefusal(service, action)?.let { return it }
        val executed = onMain { op(service) } ?: false
        return if (executed) ok() else serviceError(service, "GLOBAL_ACTION_FAILED", "$action failed")
    }

    private fun screenshot(payload: JSONObject): JSONObject {
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        serviceRefusal(service, "takeScreenshot")?.let { return it }
        val maxDim = payload.optInt("maxDim", 1024)
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<QuantyAccessibilityService.ScreenshotOutcome>(1)
        val executor = Executor { command -> mainHandler.post(command) }
        mainHandler.post {
            try {
                service.takeScreenshotSafe(maxDim, executor) { outcome ->
                    holder[0] = outcome
                    latch.countDown()
                }
            } catch (e: Exception) {
                holder[0] = QuantyAccessibilityService.ScreenshotOutcome(
                    ok = false,
                    code = "SCREENSHOT_FAILED",
                    message = e.message ?: "Screenshot failed",
                )
                latch.countDown()
            }
        }
        if (!latch.await(12, TimeUnit.SECONDS)) {
            return error("SCREENSHOT_FAILED", "Screenshot timed out")
        }
        val outcome = holder[0] ?: return error("SCREENSHOT_FAILED", "Screenshot failed")
        if (!outcome.ok || outcome.base64 == null) {
            return error(outcome.code.ifBlank { "SCREENSHOT_FAILED" }, outcome.message)
        }
        return JSONObject().apply {
            put("ok", true)
            put("implemented", true)
            put("format", "image/jpeg")
            put("width", outcome.width)
            put("height", outcome.height)
            put("bytes", outcome.bytes)
            put("base64", outcome.base64)
            put("capturedAt", System.currentTimeMillis())
        }
    }

    private fun drawGuideInk(payload: JSONObject): JSONObject {
        val service = QuantyAccessibilityService.get()
            ?: return error("ACCESSIBILITY_DISCONNECTED", "Accessibility service is not connected")
        if (service.isHandoffPaused()) {
            return error(QuantyAccessibilityService.HANDOFF_WAITING_USER, "Handoff active; guide ink cleared")
        }
        val steps = payload.optJSONArray("steps")
        if (steps == null || steps.length() == 0) {
            return error("INVALID_ARGUMENT", "steps must be a non-empty array")
        }
        val drawn = onMain { service.drawGuideInk(steps) } ?: false
        return if (drawn) {
            JSONObject().apply {
                put("ok", true)
                put("steps", steps.length())
            }
        } else {
            error("INK_FAILED", "Guide ink could not be drawn")
        }
    }

    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try {
                block()
            } catch (ignored: Exception) {
                null
            }
        }
        var result: T? = null
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                result = block()
            } catch (ignored: Exception) {
            } finally {
                latch.countDown()
            }
        }
        return try {
            latch.await(8, TimeUnit.SECONDS)
            result
        } catch (ignored: Exception) {
            null
        }
    }
}

/** Platform JobService (no extra dependency) that runs [QuantyRelayWorker.runOnce] off the main thread. */
class QuantyRelayJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val thread = Thread {
            val ok = try {
                QuantyRelayWorker.runOnce(applicationContext)
            } catch (ignored: Exception) {
                false
            }
            jobFinished(params, !ok)
        }
        thread.isDaemon = true
        thread.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}

/** Schedules the periodic + immediate relay jobs when pairing completes. */
object QuantyRelayScheduler {
    const val JOB_PERIODIC = 4801
    const val JOB_IMMEDIATE = 4802
    private const val PERIOD_MS = 15L * 60L * 1000L

    fun schedule(context: Context) {
        try {
            val app = context.applicationContext
            val jm = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val component = ComponentName(app, QuantyRelayJobService::class.java)
            val periodic = JobInfo.Builder(JOB_PERIODIC, component)
                .setPeriodic(PERIOD_MS)
                .build()
            jm.schedule(periodic)
            val immediate = JobInfo.Builder(JOB_IMMEDIATE, component)
                .setBackoffCriteria(10_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            jm.schedule(immediate)
        } catch (ignored: Exception) {
        }
    }

    fun cancel(context: Context) {
        try {
            val app = context.applicationContext
            val jm = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            jm.cancel(JOB_PERIODIC)
            jm.cancel(JOB_IMMEDIATE)
        } catch (ignored: Exception) {
        }
    }
}
