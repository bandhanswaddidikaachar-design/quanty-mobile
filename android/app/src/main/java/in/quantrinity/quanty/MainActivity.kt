package `in`.quantrinity.quanty

import android.content.Intent
import android.os.Bundle
import android.webkit.WebView
import androidx.core.view.WindowCompat
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {

    private var lastDeepLinkUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(QuantyControlPlugin::class.java)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // BridgeActivity.load() already forwards the launch intent to onNewIntent(intent).
        // Keep this guard for any launch path that did not go through that virtual call.
        val launchData = intent?.data
        if (launchData != null && launchData.scheme == QUANTY_SCHEME) {
            val url = launchData.toString()
            if (url != lastDeepLinkUrl) {
                processDeepLink(url, coldStart = true)
            }
        }
    }

    /**
     * quanty:// deep links (quanty://auth/callback, quanty://pair?code=...) are delivered to
     * this singleTask activity. The remote web app at quanty.quantrinity.in does not bundle
     * src/deep-link.ts, so relay the URL into the WebView through window.__quantyDeepLink(url)
     * and a DOM CustomEvent('quanty:deep-link', { detail: url }) the page can listen for.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val data = intent.data
        if (data == null || data.scheme != QUANTY_SCHEME) return
        processDeepLink(data.toString(), coldStart = false)
    }

    private fun processDeepLink(url: String, coldStart: Boolean) {
        lastDeepLinkUrl = url
        val currentBridge = getBridge() ?: return
        val webView = currentBridge.webView ?: return
        val isAuthCallback = url.startsWith(AUTH_CALLBACK_PREFIX)
        val currentUrl = webView.url
        val onAppOrigin = currentUrl != null && currentUrl.startsWith(APP_ORIGIN)
        if (isAuthCallback && (coldStart || !onAppOrigin)) {
            // Fallback for custom-tab PKCE sign-in: return to the app origin so the page can
            // finish the exchange; the relayed deep link below still reaches the page.
            webView.loadUrl(APP_URL)
        }
        deliverDeepLink(webView, url, DEEP_LINK_ATTEMPTS)
    }

    /**
     * Wait briefly for the current document to finish loading (cold start / auth fallback),
     * then dispatch the deep link into the page. Bounded attempts keep this safe if the page
     * never reaches 100% (for example when the error page is showing).
     */
    private fun deliverDeepLink(webView: WebView, url: String, remainingAttempts: Int) {
        if (webView.progress >= 100 || remainingAttempts <= 0) {
            webView.evaluateJavascript(deepLinkScript(url), null)
            return
        }
        webView.postDelayed({ deliverDeepLink(webView, url, remainingAttempts - 1) }, DEEP_LINK_POLL_MS)
    }

    private fun deepLinkScript(url: String): String {
        val quoted = "\"" + url
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t") + "\""
        return "(function(){try{var u=$quoted;" +
            "if(typeof window.__quantyDeepLink==='function'){window.__quantyDeepLink(u);}" +
            "window.dispatchEvent(new CustomEvent('quanty:deep-link',{detail:u}));" +
            "}catch(e){}})();"
    }

    companion object {
        private const val QUANTY_SCHEME = "quanty"
        private const val AUTH_CALLBACK_PREFIX = "quanty://auth/callback"
        private const val APP_ORIGIN = "https://quanty.quantrinity.in"
        private const val APP_URL = "https://quanty.quantrinity.in/"
        private const val DEEP_LINK_POLL_MS = 200L
        private const val DEEP_LINK_ATTEMPTS = 25
    }
}
