package org.telegram.max

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.json.JSONObject
import java.util.UUID
import kotlin.math.roundToInt

/** Inline MAX mini-app. No native capabilities beyond readiness and closing. */
internal class MaxWebAppFragment(
    private val title: String,
    launch: MaxWebAppLaunch,
) : BaseFragment(), MaxClient.Listener {
    private var initialUrl: String? = launch.url
    private val origin = launch.origin
    private val epoch = launch.epoch
    private var profileName: String? = null
    private var view: WebView? = null
    private var script: ScriptHandler? = null
    private var busy: ProgressBar? = null
    private var failure: TextView? = null
    private var active = false
    private var revoked = false
    private var disposed = false

    private val watchOwner = object : Runnable {
        override fun run() {
            checkOwner()
            if (!revoked && !disposed && view != null) {
                AndroidUtilities.runOnUIThread(this, 250)
            }
        }
    }

    override fun onFragmentCreate(): Boolean {
        if (!MaxClient.isWebAppAccountCurrent(epoch) || !super.onFragmentCreate()) return false
        MaxClient.addListener(this)
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun createView(context: Context): View {
        actionBar.setTitle(title)
        actionBar.setBackButtonImage(R.drawable.ic_ab_back)
        actionBar.setActionBarMenuOnItemClick(object : org.telegram.ui.ActionBar.ActionBar.ActionBarMenuOnItemClick() {
            override fun onItemClick(id: Int) { if (id == -1) closeApp() }
        })
        val root = FrameLayout(context).apply {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite))
        }
        fragmentView = root
        busy = ProgressBar(context).also {
            val size = AndroidUtilities.dp(28f)
            root.addView(it, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        }
        failure = TextView(context).also {
            it.gravity = Gravity.CENTER
            it.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText))
            val padding = AndroidUtilities.dp(24f)
            it.setPadding(padding, padding, padding, padding)
            it.visibility = View.GONE
            root.addView(it, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        if (revoked || !MaxClient.isWebAppAccountCurrent(epoch)) {
            revoke()
            return root
        }
        try {
            if (Build.VERSION.SDK_INT < 26 || !FEATURES.all(WebViewFeature::isFeatureSupported)) {
                fail("Обновите Android System WebView, чтобы открыть мини-приложение")
                return root
            }
            val webView = WebView(context).also { view = it }
            val profile = "max-inline-${UUID.randomUUID()}"
            profileName = profile
            WebViewCompat.setProfile(webView, profile)
            webView.isSaveEnabled = false
            webView.isSaveFromParentEnabled = false
            webView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            webView.settings.apply {
                allowFileAccess = false
                allowContentAccess = false
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                setGeolocationEnabled(false)
                mediaPlaybackRequiresUserGesture = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                domStorageEnabled = true // isolated disposable profile, never main app storage
                javaScriptEnabled = true
            }
            webView.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) { request.deny() }
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?, callback: android.webkit.GeolocationPermissions.Callback?,
                ) { callback?.invoke(origin, false, false) }
            }
            webView.webViewClient = client()
            webView.setDownloadListener { _, _, _, _, _ -> }
            WebViewCompat.addWebMessageListener(webView, BRIDGE, setOf(origin)) { source, message, sourceOrigin, mainFrame, reply ->
                if (!mainFrame || source !== view || !active || !sameOrigin(sourceOrigin)) return@addWebMessageListener
                if (!checkOwner() || message.type != WebMessageCompat.TYPE_STRING) return@addWebMessageListener
                val raw = message.data?.takeIf { it.length <= 2048 } ?: return@addWebMessageListener
                val event = runCatching { JSONObject(raw) }.getOrNull() ?: return@addWebMessageListener
                val method = event.opt("method") as? String ?: return@addWebMessageListener
                when (method) {
                    "WebAppReady" -> busy?.visibility = View.GONE
                    "WebAppClose" -> closeApp()
                    "WebAppGetLaunchContext", "WebAppGetViewportSize" -> {
                        val payload = JSONObject()
                        when (val id = event.opt("requestId")) {
                            null, JSONObject.NULL -> Unit
                            is String, is Number, is Boolean -> {
                                val value = id.toString()
                                if (value.length > 128 || value.any { it.isISOControl() }) return@addWebMessageListener
                                payload.put("requestId", value)
                            }
                            else -> return@addWebMessageListener
                        }
                        if (method == "WebAppGetLaunchContext") {
                            payload.put("entryPoint", "inline_button")
                        } else {
                            val density = source.resources.displayMetrics.density
                            payload.put("height", (source.height / density).roundToInt())
                            payload.put("width", (source.width / density).roundToInt())
                            payload.put("isStateStable", true)
                        }
                        if (checkOwner()) reply.postMessage(JSONObject().put("method", method).put("payload", payload).toString())
                    }
                }
            }
            script = WebViewCompat.addDocumentStartJavaScript(webView, SHIM, setOf(origin))
            root.addView(webView, 0, FrameLayout.LayoutParams(-1, -1))
        } catch (_: RuntimeException) {
            fail("Не удалось открыть мини-приложение")
        }
        return root
    }

    private fun sameOrigin(uri: Uri): Boolean = MaxWebAppProtocol.httpsOrigin(uri.toString()) == origin

    private fun client() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(webView: WebView, request: WebResourceRequest): Boolean =
            !checkOwner() || !sameOrigin(request.url)

        // Background fetch interception also covers direct cross-origin main-frame POSTs,
        // which shouldOverrideUrlLoading does not see. No touching views off UI thread.
        override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse? {
            val allowed = MaxClient.isWebAppAccountCurrent(epoch) && "https".equals(request.url.scheme, true) &&
                (!request.isForMainFrame || sameOrigin(request.url))
            return if (allowed) null else WebResourceResponse("text/plain", "UTF-8", null)
        }

        override fun onPageStarted(webView: WebView, url: String, favicon: Bitmap?) {
            if (webView !== view || !checkOwner()) return
            if (!sameOrigin(Uri.parse(url))) fail("Переход по этой ссылке недоступен")
        }

        override fun onPageFinished(webView: WebView, url: String) {
            if (webView === view && checkOwner() && sameOrigin(Uri.parse(url))) busy?.visibility = View.GONE
        }

        override fun onReceivedError(webView: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (webView === view && checkOwner() && request.isForMainFrame) fail("Не удалось загрузить мини-приложение")
        }

        override fun onReceivedHttpError(webView: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (webView === view && checkOwner() && request.isForMainFrame) fail("Не удалось загрузить мини-приложение")
        }

        override fun onReceivedSslError(webView: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
        }

        override fun onRenderProcessGone(webView: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (webView === view) fail("Мини-приложение закрылось. Откройте его заново из чата")
            return true
        }
    }

    override fun onResume() {
        super.onResume()
        active = true
        if (!checkOwner()) return
        val webView = view ?: return
        webView.onResume()
        initialUrl?.let { url ->
            initialUrl = null
            if (sameOrigin(Uri.parse(url))) webView.loadUrl(url) else fail("Ссылка на мини-приложение недоступна")
        }
        AndroidUtilities.cancelRunOnUIThread(watchOwner)
        watchOwner.run()
    }

    override fun onPause() {
        active = false
        view?.onPause()
        super.onPause()
    }

    override fun onStateChanged() {
        AndroidUtilities.runOnUIThread { checkOwner() }
    }

    private fun checkOwner(): Boolean {
        if (disposed || revoked) return false
        if (MaxClient.isWebAppAccountCurrent(epoch)) return true
        revoke()
        return false
    }

    private fun revoke() {
        revoked = true
        fail("Аккаунт изменился. Откройте мини-приложение заново")
    }

    private fun closeApp() {
        release()
        finishFragment()
    }

    private fun fail(text: String) {
        release()
        busy?.visibility = View.GONE
        failure?.apply { this.text = text; visibility = View.VISIBLE }
    }

    private fun release() {
        initialUrl = null
        AndroidUtilities.cancelRunOnUIThread(watchOwner)
        val webView = view
        view = null
        if (webView != null) {
            // Each step is best-effort, including after a renderer crash. A dead profile is never reused.
            runCatching { WebViewCompat.removeWebMessageListener(webView, BRIDGE) }
            runCatching { script?.remove() }
            runCatching { webView.stopLoading() }
            runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
            runCatching { webView.clearHistory() }
            runCatching { webView.destroy() }
        }
        script = null
        profileName?.let { name -> runCatching { ProfileStore.getInstance().deleteProfile(name) } }
        profileName = null
    }

    override fun onFragmentDestroy() {
        disposed = true
        active = false
        MaxClient.removeListener(this)
        release()
        busy = null
        failure = null
        super.onFragmentDestroy()
    }

    companion object {
        private const val BRIDGE = "MaxInlineBridge"
        private val FEATURES = listOf(WebViewFeature.WEB_MESSAGE_LISTENER, WebViewFeature.DOCUMENT_START_SCRIPT, WebViewFeature.MULTI_PROFILE)
        private const val SHIM = """
            (() => {
              if (window !== window.top || !window.MaxInlineBridge) return;
              const bridge = window.MaxInlineBridge;
              bridge.onmessage = event => {
                try {
                  const reply = JSON.parse(event.data);
                  window.WebApp.sendEvent(reply.method, JSON.stringify(reply.payload));
                } catch (_) {}
              };
              window.WebViewHandler = { postEvent(method, raw) {
                if (method === 'WebAppReady' || method === 'WebAppClose') {
                  bridge.postMessage(JSON.stringify({method}));
                  return;
                }
                if (method !== 'WebAppGetLaunchContext' && method !== 'WebAppGetViewportSize') return;
                if (raw != null && (typeof raw !== 'string' || raw.length > 2048)) return;
                try {
                  const data = raw ? JSON.parse(raw) : {};
                  const requestId = data?.requestId;
                  if (requestId != null && !['string', 'number', 'boolean'].includes(typeof requestId)) return;
                  bridge.postMessage(JSON.stringify({method, requestId}));
                } catch (_) {}
              }};
            })();
        """
    }
}
