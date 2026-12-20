package `in`.quantrinity.quanty

import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * QuantyControl - native phone-control bridge for the Quanty Capacitor app.
 *
 * Hardened security model (Wave 48):
 *  - Device must be paired: deviceToken and approval verification key live in
 *    AndroidKeyStore AES-256-GCM encrypted SharedPreferences (QuantySecureStore), never plaintext.
 *  - Package allowlist is fail-closed: empty allowlist refuses app launching; the accessibility
 *    service refuses every action if its allowlist is empty or the foreground app is not listed.
 *  - Destructive actions (typeText, openUrl, share) require a REAL server-signed, single-use
 *    HMAC-SHA256 approvalTicket with canonical payload ticketId|action|target|expiresAt|nonce
 *    (verified in QuantyTicketVerifier: TICKET_INVALID / TICKET_EXPIRED / TICKET_REPLAYED /
 *    APPROVAL_REQUIRED). A bare approvalId is kept for API compatibility but is not sufficient.
 *  - Sensitive-field handoff (HANDOFF_WAITING_USER) pauses all commands until the user resumes;
 *    screenshots are refused during handoff or when a password/OTP/PIN/CAPTCHA field is present.
 *  - Guide Mode ink is a click-through accessibility overlay (QuantyInkOverlay).
 *  - Every allowed/denied action is appended to a bounded on-device audit ring (last 200).
 */
@CapacitorPlugin(name = "QuantyControl")
class QuantyControlPlugin : Plugin() {

    companion object {
        private const val PREFS = QuantySecureStore.PREFS
        private const val KEY_BASE_URL = QuantySecureStore.KEY_BASE_URL
        private const val KEY_DEVICE_ID = QuantySecureStore.KEY_DEVICE_ID
        private const val KEY_ALLOWED_PACKAGES = QuantySecureStore.KEY_ALLOWED_PACKAGES
        private const val KEY_AUDIT = "auditLog"
        private const val KEY_REQUIRE_BIOMETRIC = QuantySecureStore.KEY_REQUIRE_BIOMETRIC
        private const val AUDIT_MAX = 200
        private const val BRIDGE_VERSION = "0.2.0"
        private const val PLUGIN_PATH = "/api/plugins/quanty-phone-control"
    }

    private val prefs: SharedPreferences
        get() = QuantySecureStore.prefs(context)

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    override fun load() {
        super.load()
        QuantyAccessibilityService.handoffEventListener = { waiting, label ->
            runOnUi {
                try {
                    val data = JSObject()
                    data.put("waiting", waiting)
                    data.put(
                        "state",
                        if (waiting) QuantyAccessibilityService.HANDOFF_WAITING_USER
                        else QuantyAccessibilityService.HANDOFF_IDLE,
                    )
                    data.put("label", label)
                    notifyListeners("handoffState", data)
                } catch (ignored: Exception) {
                }
            }
        }
        try {
            if (QuantySecureStore.readDeviceToken(context).isNotBlank()) {
                QuantyRelayScheduler.schedule(context)
            }
        } catch (ignored: Exception) {
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expectedClass = QuantyAccessibilityService::class.java.name
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { entry ->
            val cn = ComponentName.unflattenFromString(entry.trim())
            cn != null && cn.packageName == context.packageName && cn.className == expectedClass
        }
    }

    private fun runOnUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private fun nowIso(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun audit(action: String, target: String, result: String, detail: String = "") {
        synchronized(this) {
            val arr = try {
                JSONArray(prefs.getString(KEY_AUDIT, "[]"))
            } catch (ignored: Exception) {
                JSONArray()
            }
            val entry = JSONObject()
            entry.put("ts", nowIso())
            entry.put("action", action)
            entry.put("target", target.take(120))
            entry.put("result", result)
            entry.put("detail", detail.take(200))
            arr.put(entry)
            val trimmed = JSONArray()
            val start = if (arr.length() > AUDIT_MAX) arr.length() - AUDIT_MAX else 0
            for (i in start until arr.length()) trimmed.put(arr.get(i))
            prefs.edit().putString(KEY_AUDIT, trimmed.toString()).apply()
        }
    }

    private fun readAllowedPackages(): Set<String> =
        (prefs.getStringSet(KEY_ALLOWED_PACKAGES, emptySet()) ?: emptySet())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    private fun validateBaseUrl(raw: String?): String? {
        val base = raw?.trim().orEmpty().trimEnd('/')
        if (base.isEmpty()) return null
        val isLocalDebug = base.startsWith("http://10.0.2.2") || base.startsWith("http://localhost")
        if (!base.startsWith("https://") && !isLocalDebug) return null
        return base
    }

    private fun storePairing(
        baseUrl: String,
        token: String,
        deviceId: String,
        allowed: Collection<String>,
        hmacSecret: String,
        requireBiometric: Boolean,
    ) {
        QuantySecureStore.writeDeviceToken(context, token)
        QuantySecureStore.writeHmacSecret(context, hmacSecret)
        prefs.edit()
            .putString(KEY_BASE_URL, baseUrl)
            .putString(KEY_DEVICE_ID, deviceId)
            .putBoolean(KEY_REQUIRE_BIOMETRIC, requireBiometric)
            .apply()
        QuantyAccessibilityService.updateAllowlist(context, allowed)
        QuantyRelayScheduler.schedule(context)
    }

    private fun guard(
        call: PluginCall,
        action: String,
        risk: String,
        targetPackage: String? = null,
        ticketTarget: String? = null,
    ): Boolean {
        val token = QuantySecureStore.readDeviceToken(context)
        if (token.isBlank()) {
            audit(action, targetPackage ?: action, "denied", "not_paired")
            call.reject(
                "Device is not paired. Call setPairing() with a server-issued device token first.",
                "NOT_PAIRED",
            )
            return false
        }
        val service = QuantyAccessibilityService.get()
        if (risk != "none" && service?.isHandoffPaused() == true) {
            audit(action, targetPackage ?: action, "denied", "handoff_waiting_user")
            call.reject(
                "Quanty is paused for a sensitive-field handoff. Finish the step yourself and tap Done — Resume Agent.",
                QuantyAccessibilityService.HANDOFF_WAITING_USER,
            )
            return false
        }
        val allowed = readAllowedPackages()
        if (targetPackage != null && (allowed.isEmpty() || !allowed.contains(targetPackage))) {
            audit(action, targetPackage, "denied", "package_not_allowed")
            call.reject(
                "Package $targetPackage is not in the paired allowlist. Configure allowedPackages before launching apps.",
                "PACKAGE_NOT_ALLOWED",
            )
            return false
        }
        if (risk == "destructive") {
            val canonicalAction = QuantyTicketVerifier.canonicalAction(action)
            val ticket = call.getString("approvalTicket") ?: call.getString("approvalId")
            val target = ticketTarget ?: ""
            val verification = QuantyTicketVerifier.verify(context, canonicalAction, target, ticket)
            if (!verification.ok) {
                val code = verification.code.ifBlank { "APPROVAL_REQUIRED" }
                audit(action, targetPackage ?: action, "denied", code.lowercase(Locale.US))
                call.reject(
                    verification.message.ifBlank { "This action requires a server-signed approvalTicket" },
                    code,
                )
                return false
            }
        }
        return true
    }

    private fun requireService(call: PluginCall): QuantyAccessibilityService? {
        if (!isAccessibilityEnabled()) {
            call.reject(
                "Quanty Phone Control accessibility service is not enabled. Open Settings > Accessibility > Quanty and turn it on.",
                "ACCESSIBILITY_DISABLED",
            )
            return null
        }
        val service = QuantyAccessibilityService.get()
        if (service == null) {
            call.reject(
                "Quanty accessibility service is enabled but not connected yet. Toggle it off and on in Settings > Accessibility.",
                "ACCESSIBILITY_DISCONNECTED",
            )
            return null
        }
        return service
    }

    /** Re-checks the in-service fail-closed allowlist/handoff gate and maps refusals to plugin errors. */
    private fun precheckServiceAction(
        call: PluginCall,
        service: QuantyAccessibilityService,
        action: String,
    ): Boolean {
        val refusal = service.checkActionAllowed(action)
        if (refusal == null) return true
        val code = when (refusal) {
            QuantyAccessibilityService.HANDOFF_WAITING_USER -> QuantyAccessibilityService.HANDOFF_WAITING_USER
            else -> "PACKAGE_NOT_ALLOWED"
        }
        val message = when (refusal) {
            QuantyAccessibilityService.HANDOFF_WAITING_USER ->
                "Quanty is paused for a sensitive-field handoff. Finish the step yourself and tap Done — Resume Agent."
            "NO_ALLOWLIST" ->
                "No packages are allowlisted for Quanty Phone Control. Set allowedPackages before controlling the phone."
            else ->
                "Foreground package '${service.activePackage()}' is not in the Quanty allowlist."
        }
        audit(action, service.activePackage().ifBlank { "screen" }, "denied", refusal.lowercase(Locale.US))
        call.reject(message, code)
        return false
    }

    private fun promptBiometric(
        reason: String,
        onApproved: () -> Unit,
        onDenied: () -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < 28) {
            onDenied()
            return
        }
        val act = activity as? FragmentActivity
        if (act == null) {
            onDenied()
            return
        }
        try {
            val settled = AtomicBoolean(false)
            fun approveOnce() {
                if (settled.compareAndSet(false, true)) runOnUi { onApproved() }
            }
            fun denyOnce() {
                if (settled.compareAndSet(false, true)) runOnUi { onDenied() }
            }
            val prompt = BiometricPrompt.Builder(act)
                .setTitle("Confirm in Quanty")
                .setSubtitle(reason.take(120))
                .setNegativeButton(
                    "Cancel",
                    act.mainExecutor,
                    DialogInterface.OnClickListener { _, _ -> denyOnce() },
                )
                .build()
            prompt.authenticate(
                CancellationSignal(),
                act.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        approveOnce()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        denyOnce()
                    }

                    override fun onAuthenticationFailed() {
                        // Prompt stays open for another attempt.
                    }
                },
            )
        } catch (ignored: Exception) {
            onDenied()
        }
    }

    private fun withBiometricOrRun(call: PluginCall, action: String, reason: String, block: () -> Unit) {
        val required = (call.getBoolean("requireBiometric") ?: false) ||
            prefs.getBoolean(KEY_REQUIRE_BIOMETRIC, false)
        if (!required) {
            block()
            return
        }
        promptBiometric(
            reason,
            onApproved = { block() },
            onDenied = {
                audit(action, "device", "denied", "biometric_required")
                call.reject("Biometric confirmation is required for this action", "BIOMETRIC_REQUIRED")
            },
        )
    }

    private fun serviceErrorCode(refusal: String): String = when (refusal) {
        QuantyAccessibilityService.HANDOFF_WAITING_USER -> QuantyAccessibilityService.HANDOFF_WAITING_USER
        "NO_ALLOWLIST", "PACKAGE_NOT_ALLOWED" -> "PACKAGE_NOT_ALLOWED"
        else -> refusal
    }

    // ---------------------------------------------------------------------
    // Device + pairing
    // ---------------------------------------------------------------------

    @PluginMethod
    fun getDeviceInfo(call: PluginCall) {
        val ret = JSObject()
        ret.put("platform", "android")
        ret.put("bridgeVersion", BRIDGE_VERSION)
        ret.put("manufacturer", Build.MANUFACTURER)
        ret.put("model", Build.MODEL)
        ret.put("device", Build.DEVICE)
        ret.put("release", Build.VERSION.RELEASE)
        ret.put("androidSdk", Build.VERSION.SDK_INT)
        ret.put("packageName", context.packageName)
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            ret.put("appVersion", info.versionName ?: "unknown")
            ret.put("versionCode", if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong())
        } catch (ignored: Exception) {
            ret.put("appVersion", "unknown")
        }
        ret.put("accessibilityEnabled", isAccessibilityEnabled())
        ret.put("accessibilityConnected", QuantyAccessibilityService.isConnected())
        ret.put("paired", QuantySecureStore.readDeviceToken(context).isNotBlank())
        ret.put("hasApprovalKey", QuantySecureStore.readHmacSecret(context).isNotBlank())
        val service = QuantyAccessibilityService.get()
        ret.put("handoffState", service?.handoffState() ?: QuantyAccessibilityService.HANDOFF_IDLE)
        ret.put("handoffWaiting", service?.isHandoffPaused() ?: false)
        call.resolve(ret)
    }

    @PluginMethod
    fun setPairing(call: PluginCall) {
        val baseUrl = validateBaseUrl(call.getString("baseUrl"))
        if (baseUrl == null) {
            call.reject(
                "baseUrl must be https:// (http://localhost / 10.0.2.2 allowed for debug only)",
                "INVALID_BASE_URL",
            )
            return
        }
        val token = (call.getString("deviceToken") ?: "").trim()
        val deviceId = (call.getString("deviceId") ?: "").trim()
        if (token.length < 24) {
            call.reject("deviceToken must be at least 24 characters", "INVALID_TOKEN")
            return
        }
        if (deviceId.isEmpty()) {
            call.reject("deviceId is required", "INVALID_DEVICE_ID")
            return
        }
        val allowed = HashSet<String>()
        val allowedArr: JSONArray? = call.getData().optJSONArray("allowedPackages")
        if (allowedArr != null) {
            for (i in 0 until allowedArr.length()) {
                val pkg = allowedArr.optString(i, "").trim()
                if (pkg.isNotEmpty()) allowed.add(pkg)
            }
        }
        val hmacSecret = (call.getString("hmacSecret") ?: "").trim()
        val requireBiometric = call.getBoolean("requireBiometric") ?: false
        try {
            storePairing(baseUrl, token, deviceId, allowed, hmacSecret, requireBiometric)
        } catch (e: Exception) {
            call.reject("Could not store pairing securely: ${e.message}", "PAIRING_STORAGE_FAILED")
            return
        }
        audit("setPairing", deviceId, "ok", "allowlist=${allowed.size}")
        call.resolve(JSObject().apply {
            put("paired", true)
            put("baseUrl", baseUrl)
            put("deviceId", deviceId)
            put("allowedPackages", allowed.size)
            put("hasApprovalKey", hmacSecret.isNotBlank())
        })
    }

    @PluginMethod
    fun pairWithCode(call: PluginCall) {
        val baseUrl = validateBaseUrl(call.getString("baseUrl"))
        if (baseUrl == null) {
            call.reject(
                "baseUrl must be https:// (http://localhost / 10.0.2.2 allowed for debug only)",
                "INVALID_BASE_URL",
            )
            return
        }
        val code = (call.getString("code") ?: "").trim()
        if (code.isEmpty()) {
            call.reject("Pairing code is required", "INVALID_CODE")
            return
        }
        val sessionToken = (call.getString("sessionToken") ?: "").trim()
        val deviceName = (call.getString("name") ?: Build.MODEL ?: "Android device").take(80)
        Thread {
            try {
                val payload = JSONObject().apply {
                    put("code", code)
                    put("name", deviceName)
                    put("platform", "android")
                    put("model", Build.MODEL ?: "android")
                    put("manufacturer", Build.MANUFACTURER ?: "unknown")
                    put("capabilities", JSONArray().apply {
                        put("accessibility")
                        put("screenshot")
                        put("notifications_opt_in")
                        put("guide_ink")
                        put("biometric")
                    })
                }
                val conn = (URL("$baseUrl$PLUGIN_PATH/pair").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000
                    readTimeout = 20000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Accept", "application/json")
                    if (sessionToken.isNotBlank()) {
                        setRequestProperty("X-Hermes-Session-Token", sessionToken)
                        setRequestProperty("Authorization", "Bearer $sessionToken")
                    }
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                conn.disconnect()
                if (status !in 200..299) {
                    val detail = try {
                        JSONObject(body).optString("detail", "HTTP $status")
                    } catch (ignored: Exception) {
                        "HTTP $status"
                    }
                    runOnUi {
                        audit("pairWithCode", "device", "failed", "status=$status")
                        call.reject("Pairing failed: $detail", "PAIRING_FAILED")
                    }
                    return@Thread
                }
                val res = JSONObject(body)
                val deviceToken = res.optString("device_token", "")
                val deviceId = res.optString("device_id", "")
                val hmacSecret = res.optString("hmac_secret", "")
                if (deviceToken.length < 24 || deviceId.isBlank()) {
                    runOnUi { call.reject("Pairing response was missing device credentials", "PAIRING_FAILED") }
                    return@Thread
                }
                val policy = res.optJSONObject("policy")
                val allowed = ArrayList<String>()
                policy?.optJSONArray("allowed_packages")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i, "").trim()
                        if (pkg.isNotEmpty()) allowed.add(pkg)
                    }
                }
                val requireBio = policy?.optJSONObject("options")?.optBoolean("require_biometric", false) ?: false
                runOnUi {
                    try {
                        storePairing(baseUrl, deviceToken, deviceId, allowed, hmacSecret, requireBio)
                        audit("pairWithCode", deviceId, "ok", "allowlist=${allowed.size}")
                        call.resolve(JSObject().apply {
                            put("paired", true)
                            put("deviceId", deviceId)
                            put("baseUrl", baseUrl)
                            put("allowedPackages", allowed.size)
                            put("hasApprovalKey", hmacSecret.isNotBlank())
                        })
                    } catch (e: Exception) {
                        call.reject("Could not store pairing securely: ${e.message}", "PAIRING_STORAGE_FAILED")
                    }
                }
            } catch (e: Exception) {
                runOnUi {
                    audit("pairWithCode", "device", "failed", e.javaClass.simpleName)
                    call.reject("Pairing request failed: ${e.message ?: "network error"}", "PAIRING_FAILED")
                }
            }
        }.start()
    }

    @PluginMethod
    fun clearPairing(call: PluginCall) {
        QuantySecureStore.clearSecrets(context)
        QuantyTicketVerifier.clearReplayCache(context)
        prefs.edit()
            .remove(KEY_BASE_URL)
            .remove(KEY_DEVICE_ID)
            .remove(KEY_ALLOWED_PACKAGES)
            .remove(KEY_REQUIRE_BIOMETRIC)
            .apply()
        QuantyAccessibilityService.updateAllowlist(context, emptyList())
        try {
            QuantyRelayScheduler.cancel(context)
        } catch (ignored: Exception) {
        }
        QuantyAccessibilityService.get()?.clearGuideInk()
        audit("clearPairing", "device", "ok")
        call.resolve(JSObject().put("paired", false))
    }

    @PluginMethod
    fun getPairingState(call: PluginCall) {
        val allowed = readAllowedPackages()
        val allowedJson = JSONArray()
        allowed.sorted().forEach { allowedJson.put(it) }
        call.resolve(JSObject().apply {
            put("paired", QuantySecureStore.readDeviceToken(context).isNotBlank())
            put("baseUrl", prefs.getString(KEY_BASE_URL, "") ?: "")
            put("deviceId", prefs.getString(KEY_DEVICE_ID, "") ?: "")
            put("allowedPackages", allowedJson)
            put("hasApprovalKey", QuantySecureStore.readHmacSecret(context).isNotBlank())
            put("requireBiometric", prefs.getBoolean(KEY_REQUIRE_BIOMETRIC, false))
        })
    }

    @PluginMethod
    fun getAuditLog(call: PluginCall) {
        val limit = call.getData().optInt("limit", 50).coerceIn(1, AUDIT_MAX)
        val arr = try {
            JSONArray(prefs.getString(KEY_AUDIT, "[]"))
        } catch (ignored: Exception) {
            JSONArray()
        }
        val out = JSONArray()
        val start = if (arr.length() > limit) arr.length() - limit else 0
        for (i in start until arr.length()) out.put(arr.get(i))
        call.resolve(JSObject().apply {
            put("entries", out)
            put("count", out.length())
        })
    }

    // ---------------------------------------------------------------------
    // Accessibility status, handoff + settings
    // ---------------------------------------------------------------------

    @PluginMethod
    fun getAccessibilityStatus(call: PluginCall) {
        val service = QuantyAccessibilityService.get()
        call.resolve(JSObject().apply {
            put("enabled", isAccessibilityEnabled())
            put("connected", QuantyAccessibilityService.isConnected())
            put("handoffState", service?.handoffState() ?: QuantyAccessibilityService.HANDOFF_IDLE)
            put("handoffWaiting", service?.isHandoffPaused() ?: false)
        })
    }

    @PluginMethod
    fun openAccessibilitySettings(call: PluginCall) {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            call.resolve(JSObject().put("opened", true))
        } catch (e: Exception) {
            call.reject("Could not open Accessibility settings: ${e.message}", "SETTINGS_FAILED")
        }
    }

    @PluginMethod
    fun getHandoffState(call: PluginCall) {
        val service = QuantyAccessibilityService.get()
        call.resolve(JSObject().apply {
            put("state", service?.handoffState() ?: QuantyAccessibilityService.HANDOFF_IDLE)
            put("waiting", service?.isHandoffPaused() ?: false)
            put("label", service?.handoffReason() ?: "")
            put("serviceConnected", service != null)
        })
    }

    @PluginMethod
    fun resumeAfterHandoff(call: PluginCall) {
        val service = QuantyAccessibilityService.get()
        service?.resumeAfterHandoff()
        audit("resumeAfterHandoff", "screen", "ok")
        call.resolve(JSObject().apply {
            put("ok", true)
            put("state", QuantyAccessibilityService.HANDOFF_IDLE)
            put("serviceConnected", service != null)
        })
    }

    @PluginMethod
    fun getNotificationAccessStatus(call: PluginCall) {
        call.resolve(JSObject().apply {
            put("available", true)
            put("enabled", QuantyNotificationListenerService.isEnabled(context))
            put("connected", QuantyNotificationListenerService.isConnected())
            put("optInRequired", true)
        })
    }

    @PluginMethod
    fun openNotificationAccessSettings(call: PluginCall) {
        try {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            call.resolve(JSObject().put("opened", true))
        } catch (e: Exception) {
            call.reject("Could not open Notification access settings: ${e.message}", "SETTINGS_FAILED")
        }
    }

    @PluginMethod
    fun biometricApproval(call: PluginCall) {
        if (!guard(call, "biometricApproval", "read")) return
        if (Build.VERSION.SDK_INT < 28) {
            call.reject("BiometricPrompt requires Android 9 (API 28) or newer", "BIOMETRIC_UNAVAILABLE")
            return
        }
        val reason = (call.getString("reason") ?: "Confirm high-risk action").take(120)
        promptBiometric(
            reason,
            onApproved = {
                audit("biometricApproval", "device", "ok")
                call.resolve(JSObject().apply {
                    put("approved", true)
                    put("method", "biometric")
                })
            },
            onDenied = {
                audit("biometricApproval", "device", "denied")
                call.reject("Biometric confirmation was cancelled or unavailable", "BIOMETRIC_REQUIRED")
            },
        )
    }

    // ---------------------------------------------------------------------
    // App / device primitives
    // ---------------------------------------------------------------------

    @PluginMethod
    fun listApps(call: PluginCall) {
        if (!guard(call, "listApps", "read")) return
        try {
            val includeSystem = call.getBoolean("includeSystem") ?: false
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(intent, 0)
            val seen = HashSet<String>()
            val apps = ArrayList<Pair<String, JSONObject>>()
            for (ri in resolved) {
                val pkg = ri.activityInfo.applicationInfo.packageName
                if (pkg == context.packageName || seen.contains(pkg)) continue
                val isSystem = (ri.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!includeSystem && isSystem) continue
                seen.add(pkg)
                val label = try {
                    ri.loadLabel(pm).toString()
                } catch (ignored: Exception) {
                    pkg
                }
                val obj = JSONObject()
                obj.put("packageName", pkg)
                obj.put("label", label)
                obj.put("system", isSystem)
                apps.add(Pair(label.lowercase(Locale.US), obj))
            }
            apps.sortBy { it.first }
            val arr = JSONArray()
            apps.forEach { arr.put(it.second) }
            audit("listApps", "device", "ok", "count=${arr.length()}")
            call.resolve(JSObject().apply {
                put("apps", arr)
                put("count", arr.length())
            })
        } catch (e: Exception) {
            call.reject("listApps failed: ${e.message}", "LIST_APPS_FAILED")
        }
    }

    @PluginMethod
    fun openApp(call: PluginCall) {
        val pkg = call.getString("packageName")?.trim() ?: ""
        if (pkg.isEmpty()) {
            call.reject("packageName is required", "INVALID_ARGUMENT")
            return
        }
        if (!guard(call, "openApp", "control", pkg)) return
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
        if (launch == null) {
            audit("openApp", pkg, "failed", "no_launcher_activity")
            call.reject("No launchable activity for package $pkg", "APP_NOT_FOUND")
            return
        }
        try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            audit("openApp", pkg, "ok")
            call.resolve(JSObject().apply {
                put("opened", true)
                put("packageName", pkg)
            })
        } catch (e: Exception) {
            audit("openApp", pkg, "failed", e.message ?: "start_failed")
            call.reject("Could not open app $pkg: ${e.message}", "OPEN_APP_FAILED")
        }
    }

    @PluginMethod
    fun openUrl(call: PluginCall) {
        val url = call.getString("url")?.trim() ?: ""
        if (url.isEmpty()) {
            call.reject("url is required", "INVALID_ARGUMENT")
            return
        }
        val uri = Uri.parse(url)
        if (uri.scheme != "https" && uri.scheme != "http") {
            call.reject("Only http/https URLs are allowed", "INVALID_URL")
            return
        }
        val target = QuantyTicketVerifier.computeTarget("phone_open_url", url = url)
        if (!guard(call, "openUrl", "destructive", ticketTarget = target)) return
        withBiometricOrRun(call, "openUrl", "Open link ${uri.host ?: "URL"}") {
            try {
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                audit("openUrl", uri.host ?: "url", "ok")
                call.resolve(JSObject().apply {
                    put("opened", true)
                    put("host", uri.host ?: "")
                })
            } catch (e: Exception) {
                audit("openUrl", uri.host ?: "url", "failed", e.message ?: "start_failed")
                call.reject("Could not open URL: ${e.message}", "OPEN_URL_FAILED")
            }
        }
    }

    @PluginMethod
    fun share(call: PluginCall) {
        val text = call.getString("text") ?: ""
        if (text.isBlank()) {
            call.reject("text is required", "INVALID_ARGUMENT")
            return
        }
        val target = QuantyTicketVerifier.computeTarget("phone_share", text = text)
        if (!guard(call, "share", "destructive", ticketTarget = target)) return
        withBiometricOrRun(call, "share", "Share text from Quanty") {
            try {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                val chooser = Intent.createChooser(send, call.getString("title") ?: "Share with Quanty").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(chooser)
                audit("share", "chooser", "ok", "chars=${text.length}")
                call.resolve(JSObject().put("opened", true))
            } catch (e: Exception) {
                audit("share", "chooser", "failed", e.message ?: "start_failed")
                call.reject("Could not open share sheet: ${e.message}", "SHARE_FAILED")
            }
        }
    }

    @PluginMethod
    fun toast(call: PluginCall) {
        val text = call.getString("text")?.trim() ?: ""
        if (text.isEmpty()) {
            call.reject("text is required", "INVALID_ARGUMENT")
            return
        }
        if (!guard(call, "toast", "control")) return
        mainHandler.post {
            Toast.makeText(context.applicationContext, text.take(200), Toast.LENGTH_SHORT).show()
        }
        audit("toast", "screen", "ok")
        call.resolve(JSObject().put("shown", true))
    }

    // ---------------------------------------------------------------------
    // Accessibility tree + gestures
    // ---------------------------------------------------------------------

    @PluginMethod
    fun readScreen(call: PluginCall) {
        if (!guard(call, "readScreen", "read")) return
        val service = requireService(call) ?: return
        if (!precheckServiceAction(call, service, "readScreen")) return
        try {
            val maxNodes = call.getData().optInt("maxNodes", 120)
            val screen = service.readScreen(maxNodes)
            val refused = screen.optString("refused", "")
            if (refused.isNotEmpty()) {
                val code = serviceErrorCode(refused)
                audit("readScreen", service.activePackage().ifBlank { "screen" }, "denied", refused.lowercase(Locale.US))
                call.reject("readScreen refused: $refused", code)
                return
            }
            val handoff = screen.optJSONObject("handoff")
            val detail = "nodes=${screen.optInt("nodeCount", 0)}" +
                if (handoff?.optBoolean("required", false) == true) ";handoff=HANDOFF_WAITING_USER" else ""
            audit("readScreen", screen.optString("package", "screen"), "ok", detail)
            call.resolve(JSObject(screen.toString()))
        } catch (e: Exception) {
            audit("readScreen", "screen", "failed", e.message ?: "read_failed")
            call.reject("readScreen failed: ${e.message}", "SCREEN_READ_FAILED")
        }
    }

    @PluginMethod
    fun clickNode(call: PluginCall) {
        val nodeId = call.getString("nodeId") ?: ""
        if (nodeId.isBlank()) {
            call.reject("nodeId is required", "INVALID_ARGUMENT")
            return
        }
        if (!guard(call, "clickNode", "control")) return
        val service = requireService(call) ?: return
        if (!precheckServiceAction(call, service, "clickNode")) return
        runOnUi {
            val ok = service.clickNode(nodeId)
            audit("clickNode", nodeId, if (ok) "ok" else "failed")
            if (ok) {
                call.resolve(JSObject().put("ok", true))
            } else {
                val code = if (service.isHandoffPaused()) {
                    QuantyAccessibilityService.HANDOFF_WAITING_USER
                } else {
                    "CLICK_FAILED"
                }
                call.reject(
                    if (code == QuantyAccessibilityService.HANDOFF_WAITING_USER) {
                        "Quanty paused for a sensitive-field handoff. Tap Done — Resume Agent."
                    } else {
                        "Node $nodeId could not be clicked"
                    },
                    code,
                )
            }
        }
    }

    @PluginMethod
    fun typeText(call: PluginCall) {
        val nodeId = call.getString("nodeId") ?: ""
        val text = call.getString("text") ?: ""
        if (nodeId.isBlank()) {
            call.reject("nodeId is required", "INVALID_ARGUMENT")
            return
        }
        val target = QuantyTicketVerifier.computeTarget("phone_type_text", nodeId = nodeId, text = text)
        if (!guard(call, "typeText", "destructive", ticketTarget = target)) return
        val service = requireService(call) ?: return
        if (!precheckServiceAction(call, service, "typeText")) return
        withBiometricOrRun(call, "typeText", "Type text into the phone") {
            runOnUi {
                val ok = service.setTextOnNode(nodeId, text)
                audit("typeText", nodeId, if (ok) "ok" else "failed", "chars=${text.length}")
                if (ok) {
                    call.resolve(JSObject().put("ok", true))
                } else {
                    val code = if (service.isHandoffPaused()) {
                        QuantyAccessibilityService.HANDOFF_WAITING_USER
                    } else {
                        "TYPE_FAILED"
                    }
                    call.reject(
                        if (code == QuantyAccessibilityService.HANDOFF_WAITING_USER) {
                            "Quanty paused for a sensitive-field handoff. Tap Done — Resume Agent."
                        } else {
                            "Node $nodeId is not an editable non-sensitive field or rejected text"
                        },
                        code,
                    )
                }
            }
        }
    }

    @PluginMethod
    fun tap(call: PluginCall) {
        if (!guard(call, "tap", "control")) return
        val service = requireService(call) ?: return
        if (!precheckServiceAction(call, service, "tap")) return
        val data = call.getData()
        val x = data.optDouble("x", Double.NaN)
        val y = data.optDouble("y", Double.NaN)
        if (x.isNaN() || y.isNaN()) {
            call.reject("x and y are required", "INVALID_ARGUMENT")
            return
        }
        runOnUi {
            val ok = service.tap(x.toFloat(), y.toFloat())
            audit("tap", "screen", if (ok) "ok" else "failed", "${x.toInt()},${y.toInt()}")
            if (ok) call.resolve(JSObject().put("ok", true))
            else call.reject("Tap gesture was not dispatched", "GESTURE_FAILED")
        }
    }

    @PluginMethod
    fun swipe(call: PluginCall) {
        if (!guard(call, "swipe", "control")) return
        val service = requireService(call) ?: return
        if (!precheckServiceAction(call, service, "swipe")) return
        val data = call.getData()
        val x1 = data.optDouble("x1", Double.NaN)
        val y1 = data.optDouble("y1", Double.NaN)
        val x2 = data.optDouble("x2", Double.NaN)
        val y2 = data.optDouble("y2", Double.NaN)
        if (x1.isNaN() || y1.isNaN() || x2.isNaN() || y2.isNaN()) {
            call.reject("x1, y1, x2, y2 are required", "INVALID_ARGUMENT")
            return
        }
        val duration = data.optLong("durationMs", 250L)
        runOnUi {
            val ok = service.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), duration)
            audit(
                "swipe",
                "screen",
                if (ok) "ok" else "failed",
                "${x1.toInt()},${y1.toInt()}->${x2.toInt()},${y2.toInt()}",
            )
            if (ok) call.resolve(JSObject().put("ok", true))
            else call.reject("Swipe gesture was not dispatched", "GESTURE_FAILED")
        }
    }

    @PluginMethod
    fun pressBack(call: PluginCall) {
        pressGlobal(call, "pressBack", "Back") { it.pressBack() }
    }

    @PluginMethod
    fun pressHome(call: PluginCall) {
        pressGlobal(call, "pressHome", "Home") { it.pressHome() }
    }

    @PluginMethod
    fun pressRecents(call: PluginCall) {
        pressGlobal(call, "pressRecents", "Recents") { it.pressRecents() }
    }

    private fun pressGlobal(
        call: PluginCall,
        action: String,
        label: String,
        op: (QuantyAccessibilityService) -> Boolean,
    ) {
        if (!guard(call, action, "control")) return
        val service = requireService(call) ?: return
        if (!precheckServiceAction(call, service, action)) return
        runOnUi {
            val ok = op(service)
            audit(action, "system", if (ok) "ok" else "failed")
            if (ok) call.resolve(JSObject().put("ok", true))
            else call.reject("$label action failed", "GLOBAL_ACTION_FAILED")
        }
    }

    // ---------------------------------------------------------------------
    // Screenshot (real, API 30+) + Guide Mode ink overlay
    // ---------------------------------------------------------------------

    @PluginMethod
    fun takeScreenshot(call: PluginCall) {
        if (!guard(call, "takeScreenshot", "read")) return
        val service = requireService(call) ?: return
        if (!precheckServiceAction(call, service, "takeScreenshot")) return
        if (service.isHandoffPaused() || service.hasPasswordFieldActive()) {
            audit("takeScreenshot", "screen", "denied", "handoff_waiting_user")
            call.reject(
                "Screenshot refused while sensitive-field handoff is active. Tap Done — Resume Agent first.",
                QuantyAccessibilityService.HANDOFF_WAITING_USER,
            )
            return
        }
        val maxDim = call.getData().optInt("maxDim", 1024)
        val executor = Executor { command -> mainHandler.post(command) }
        try {
            service.takeScreenshotSafe(maxDim, executor) { outcome ->
                runOnUi {
                    if (outcome.ok && outcome.base64 != null) {
                        audit(
                            "takeScreenshot",
                            service.activePackage().ifBlank { "screen" },
                            "ok",
                            "bytes=${outcome.bytes};${outcome.width}x${outcome.height}",
                        )
                        call.resolve(JSObject().apply {
                            put("implemented", true)
                            put("supported", true)
                            put("format", "image/jpeg")
                            put("width", outcome.width)
                            put("height", outcome.height)
                            put("bytes", outcome.bytes)
                            put("base64", outcome.base64)
                            put("package", service.activePackage())
                            put("capturedAt", System.currentTimeMillis())
                        })
                    } else {
                        val code = serviceErrorCode(outcome.code)
                        audit(
                            "takeScreenshot",
                            service.activePackage().ifBlank { "screen" },
                            "denied",
                            outcome.code.ifBlank { "screenshot_failed" }.lowercase(Locale.US),
                        )
                        call.reject(
                            outcome.message.ifBlank { "Screenshot failed" },
                            code.ifBlank { "SCREENSHOT_FAILED" },
                        )
                    }
                }
            }
        } catch (e: Exception) {
            audit("takeScreenshot", "screen", "failed", e.message ?: "screenshot_failed")
            call.reject("Screenshot failed: ${e.message}", "SCREENSHOT_FAILED")
        }
    }

    @PluginMethod
    fun drawGuideInk(call: PluginCall) {
        if (!guard(call, "drawGuideInk", "control")) return
        val service = requireService(call) ?: return
        val steps: JSONArray? = call.getData().optJSONArray("steps")
        if (steps == null || steps.length() == 0) {
            call.reject("steps must be a non-empty array of arrow/ring/callout objects", "INVALID_ARGUMENT")
            return
        }
        runOnUi {
            val ok = service.drawGuideInk(steps)
            audit("drawGuideInk", "overlay", if (ok) "ok" else "failed", "steps=${steps.length()}")
            if (ok) {
                call.resolve(JSObject().apply {
                    put("ok", true)
                    put("steps", steps.length())
                })
            } else {
                call.reject(
                    "Guide ink could not be drawn (invalid/empty steps or handoff active)",
                    "INK_FAILED",
                )
            }
        }
    }

    @PluginMethod
    fun clearGuideInk(call: PluginCall) {
        if (!guard(call, "clearGuideInk", "control")) return
        val service = QuantyAccessibilityService.get()
        service?.clearGuideInk()
        audit("clearGuideInk", "overlay", "ok")
        call.resolve(JSObject().apply {
            put("ok", true)
            put("serviceConnected", service != null)
        })
    }

    // ---------------------------------------------------------------------
    // Opt-in notifications
    // ---------------------------------------------------------------------

    @PluginMethod
    fun readNotifications(call: PluginCall) {
        if (!guard(call, "readNotifications", "read")) return
        val enabled = QuantyNotificationListenerService.isEnabled(context)
        if (!enabled) {
            call.resolve(JSObject().apply {
                put("implemented", true)
                put("available", true)
                put("enabled", false)
                put("connected", false)
                put("notifications", JSONArray())
                put("count", 0)
                put(
                    "reason",
                    "Notification access is off. Enable Quanty under Settings > Notification access to opt in.",
                )
            })
            return
        }
        val limit = call.getData().optInt("limit", 20)
        val arr = QuantyNotificationListenerService.read(limit)
        val connected = QuantyNotificationListenerService.isConnected()
        audit("readNotifications", "notifications", "ok", "count=${arr.length()}")
        call.resolve(JSObject().apply {
            put("implemented", true)
            put("available", true)
            put("enabled", true)
            put("connected", connected)
            put("notifications", arr)
            put("count", arr.length())
            put("reason", if (connected) "" else "Notification access is enabled but the listener is not connected yet.")
        })
    }
}
