package app.kiri.email.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.kiri.email.mail.HtmlSanitizer
import java.io.ByteArrayInputStream

/**
 * Draws cleaned mail HTML in a locked WebView so the email keeps its own styles, tables and
 * images. JavaScript, file access, cookies and storage are off. Every network request is
 * blocked; only https images on the message's image list load, and only after the user taps
 * Show remote images. Links go through [onOpenLink].
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MailHtmlView(
    html: String,
    imagesAllowed: Boolean,
    imageUrls: Set<String>,
    onOpenLink: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnOpenLink = rememberUpdatedState(onOpenLink)
    AndroidView(
        modifier = modifier.fillMaxWidth().wrapContentHeight(),
        factory = { context ->
            MailWebView(context).apply {
                onLink = { url -> latestOnOpenLink.value(url) }
            }
        },
        onRelease = { it.destroy() },
        update = { view ->
            view.onLink = { url -> latestOnOpenLink.value(url) }
            view.updateContent(html, imagesAllowed, imageUrls)
        },
    )
}

private class MailWebView(context: Context) : WebView(context) {
    var onLink: (String) -> Unit = {}

    @Volatile
    private var allowImages = false

    @Volatile
    private var allowedUrls: Set<String> = emptySet()
    private var lastHtml: String? = null
    private var lastAllow = false

    init {
        settings.javaScriptEnabled = false
        settings.domStorageEnabled = false
        settings.databaseEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.mediaPlaybackRequiresUserGesture = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        settings.blockNetworkImage = true
        CookieManager.getInstance().setAcceptCookie(false)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = false
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(AndroidColor.WHITE)
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val req = request ?: return blockedImage()
                val url = req.url?.toString().orEmpty()
                val scheme = req.url?.scheme?.lowercase()
                if (scheme == "data" || scheme == "about") return null
                val allowed = req.method.equals("GET", ignoreCase = true) &&
                    allowImages &&
                    HtmlSanitizer.isSafeImageUrl(url) &&
                    allowedUrls.contains(url) &&
                    !HtmlSanitizer.isTrackerUrl(url)
                return if (allowed) null else blockedImage()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString().orEmpty()
                if (HtmlSanitizer.isSafeLink(url)) onLink(url)
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.requestLayout()
            }
        }
    }

    fun updateContent(html: String, allow: Boolean, urls: Set<String>) {
        allowImages = allow
        allowedUrls = urls
        settings.blockNetworkImage = !allow
        if (html == lastHtml && allow == lastAllow) return
        lastHtml = html
        lastAllow = allow
        loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun blockedImage(): WebResourceResponse = WebResourceResponse(
        "image/png",
        null,
        200,
        "OK",
        emptyMap(),
        ByteArrayInputStream(BLOCKED_PIXEL),
    )

    companion object {
        private val BLOCKED_PIXEL: ByteArray by lazy {
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR4nGNgAAIAAAUAAXpeqz8AAAAASUVORK5CYII=",
                Base64.DEFAULT,
            )
        }
    }
}
