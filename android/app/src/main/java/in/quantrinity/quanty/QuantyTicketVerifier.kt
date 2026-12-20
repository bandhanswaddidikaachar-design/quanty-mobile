package `in`.quantrinity.quanty

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Server-signed, single-use approval ticket verifier.
 *
 * Canonical payload (exact, UTF-8, pipe-delimited, no spaces):
 *
 *     ticketId|action|target|expiresAt|nonce
 *
 * - action: canonical server action name ("phone_type_text", "phone_open_url", "phone_share")
 * - target:
 *     phone_type_text -> "type:<nodeId>:<sha256hex(text)>"
 *     phone_open_url  -> "url:<trimmed url>"
 *     phone_share     -> "share:sha256:<sha256hex(text)>"
 * - expiresAt: integer epoch seconds
 * - nonce: single-use random string (16 random bytes hex lowercase on the server)
 *
 * Signature: HMAC-SHA256 over the canonical payload using the paired ticket secret (UTF-8 bytes),
 * rendered as lowercase hex and compared in constant time.
 *
 * Ticket wire format: "qt1." + base64url_nopad(JSON payload) + "." + hexSignature
 * Payload JSON: {"ticketId": "...", "action": "...", "target": "...", "expiresAt": 1700000000, "nonce": "..."}
 */
object QuantyTicketVerifier {
    const val CODE_APPROVAL_REQUIRED = "APPROVAL_REQUIRED"
    const val CODE_TICKET_INVALID = "TICKET_INVALID"
    const val CODE_TICKET_EXPIRED = "TICKET_EXPIRED"
    const val CODE_TICKET_REPLAYED = "TICKET_REPLAYED"

    data class Verification(
        val ok: Boolean,
        val code: String = "",
        val message: String = "",
        val ticketId: String = "",
    )

    fun canonicalAction(action: String): String = when (action.trim()) {
        "typeText", "phone_type_text" -> "phone_type_text"
        "openUrl", "phone_open_url" -> "phone_open_url"
        "share", "phone_share" -> "phone_share"
        else -> action.trim()
    }

    fun toHex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return out.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256Hex(value: String): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

    fun computeTarget(
        action: String,
        nodeId: String = "",
        text: String = "",
        url: String = "",
    ): String = when (canonicalAction(action)) {
        "phone_type_text" -> "type:${nodeId.trim()}:${sha256Hex(text)}"
        "phone_open_url" -> "url:${url.trim()}"
        "phone_share" -> "share:sha256:${sha256Hex(text)}"
        else -> ""
    }

    fun verify(
        context: Context,
        action: String,
        target: String,
        ticket: String?,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
    ): Verification {
        val raw = ticket?.trim().orEmpty()
        if (raw.isEmpty()) {
            return Verification(
                false,
                CODE_APPROVAL_REQUIRED,
                "This action requires a server-signed approvalTicket",
            )
        }
        if (!raw.contains('.')) {
            return Verification(
                false,
                CODE_APPROVAL_REQUIRED,
                "approvalId alone is not accepted; pass the server-issued approvalTicket",
            )
        }
        val parts = raw.split('.')
        if (parts.size != 3 || parts[0] != "qt1") {
            return Verification(false, CODE_TICKET_INVALID, "Malformed approval ticket")
        }
        val payloadJson = try {
            val bytes = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (ignored: Exception) {
            return Verification(false, CODE_TICKET_INVALID, "Approval ticket payload is malformed")
        }
        val ticketId = payloadJson.optString("ticketId", "")
        val tAction = payloadJson.optString("action", "")
        val tTarget = payloadJson.optString("target", "")
        val expiresAt = payloadJson.optLong("expiresAt", 0L)
        val nonce = payloadJson.optString("nonce", "")
        if (ticketId.isBlank() || tAction.isBlank() || tTarget.isBlank() || nonce.isBlank() || expiresAt <= 0L) {
            return Verification(false, CODE_TICKET_INVALID, "Approval ticket is missing required fields")
        }

        val secret = QuantySecureStore.readHmacSecret(context)
        if (secret.isBlank()) {
            return Verification(
                false,
                CODE_TICKET_INVALID,
                "No approval verification key is configured on this device; re-pair to receive it",
            )
        }
        val canonical = "$ticketId|$tAction|$tTarget|$expiresAt|$nonce"
        val expectedHex = try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            toHex(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)))
        } catch (ignored: Exception) {
            return Verification(false, CODE_TICKET_INVALID, "Approval ticket verification failed")
        }
        val providedHex = parts[2].trim().lowercase(Locale.US)
        val signatureOk = MessageDigest.isEqual(
            expectedHex.toByteArray(Charsets.UTF_8),
            providedHex.toByteArray(Charsets.UTF_8),
        )
        if (!signatureOk) {
            return Verification(false, CODE_TICKET_INVALID, "Approval ticket signature is invalid")
        }
        if (tAction != canonicalAction(action)) {
            return Verification(false, CODE_TICKET_INVALID, "Approval ticket is for a different action")
        }
        if (!MessageDigest.isEqual(
                tTarget.toByteArray(Charsets.UTF_8),
                target.toByteArray(Charsets.UTF_8),
            )
        ) {
            return Verification(false, CODE_TICKET_INVALID, "Approval ticket target does not match this request")
        }
        if (expiresAt <= nowSeconds) {
            return Verification(false, CODE_TICKET_EXPIRED, "Approval ticket has expired")
        }
        if (!recordNonce(context, nonce, expiresAt, nowSeconds)) {
            return Verification(false, CODE_TICKET_REPLAYED, "Approval ticket was already used")
        }
        return Verification(true, ticketId = ticketId)
    }

    /**
     * Persist a nonce in the single-use replay cache. Returns false when the nonce was already
     * recorded. Expired nonces are pruned; the cache keeps at most [MAX_NONCES] entries.
     */
    @Synchronized
    private fun recordNonce(context: Context, nonce: String, expiresAt: Long, nowSeconds: Long): Boolean {
        val prefs = QuantySecureStore.prefs(context)
        val existing = try {
            JSONArray(prefs.getString(QuantySecureStore.KEY_TICKET_NONCES, "[]"))
        } catch (ignored: Exception) {
            JSONArray()
        }
        val kept = JSONArray()
        val cutoff = nowSeconds - NONCE_RETENTION_SECONDS
        for (i in 0 until existing.length()) {
            val item = existing.optJSONObject(i) ?: continue
            val n = item.optString("n", "")
            val exp = item.optLong("exp", 0L)
            if (n.isBlank() || exp < cutoff) continue
            if (n == nonce) return false
            kept.put(JSONObject().put("n", n).put("exp", exp))
        }
        kept.put(JSONObject().put("n", nonce).put("exp", expiresAt))
        val trimmed = JSONArray()
        val start = if (kept.length() > MAX_NONCES) kept.length() - MAX_NONCES else 0
        for (i in start until kept.length()) trimmed.put(kept.get(i))
        prefs.edit().putString(QuantySecureStore.KEY_TICKET_NONCES, trimmed.toString()).commit()
        return true
    }

    private const val MAX_NONCES = 500
    private const val NONCE_RETENTION_SECONDS = 24L * 60L * 60L

    fun clearReplayCache(context: Context) {
        QuantySecureStore.prefs(context).edit()
            .remove(QuantySecureStore.KEY_TICKET_NONCES)
            .apply()
    }
}
