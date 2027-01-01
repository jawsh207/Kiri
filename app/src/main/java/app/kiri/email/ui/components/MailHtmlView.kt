package app.kiri.email.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color as AndroidColor
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.kiri.email.mail.HtmlSanitizer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Draws cleaned mail HTML in a locked WebView so the email keeps its own styles, tables and
 * images. JavaScript, file access, cookies and storage are off. Every network request is
 * blocked; only https images on the message's image list load, and only after the user taps
 * Show remote images. Allowed images are fetched by the app with redirect, type and size
 * checks. Links go through [onOpenLink], and [onHoldLink] runs on a long press. [onFailed] runs when the message keeps crashing the WebView, so
 * that it can be shown in another way.
 */
@Composable
fun MailHtmlView(
    html: String,
    imagesAllowed: Boolean,
    imageUrls: Set<String>,
    onOpenLink: (String) -> Unit,
    onHoldLink: (String) -> Unit,
    onFailed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnOpenLink = rememberUpdatedState(onOpenLink)
    val latestOnHoldLink = rememberUpdatedState(onHoldLink)
    val latestOnFailed = rememberUpdatedState(onFailed)
    // If the WebView renderer dies, make a fresh view instead of leaving a dead one on screen. Once:
    // Android can stop it to free memory, but a second time it is the message.
    var generation by remember { mutableIntStateOf(0) }
    key(generation) {
        AndroidView(
            modifier = modifier.fillMaxWidth().wrapContentHeight(),
            factory = { context ->
                MailWebView(context).apply {
                    onLink = { url -> latestOnOpenLink.value(url) }
                    onHold = { url -> latestOnHoldLink.value(url) }
                    onRendererGone = { if (generation == 0) generation++ else latestOnFailed.value() }
                }
            },
            onRelease = { it.destroy() },
            update = { view ->
                view.onLink = { url -> latestOnOpenLink.value(url) }
                view.updateContent(html, imagesAllowed, imageUrls)
            },
        )
    }
}

private class MailWebView(context: Context) : WebView(context) {
    var onLink: (String) -> Unit = {}
    var onHold: (String) -> Unit = {}
    var onRendererGone: () -> Unit = {}

    @Volatile
    private var allowImages = false

    @Volatile
    private var allowedUrls: Set<String> = emptySet()
    private val userAgent: String
    private var lastHtml: String? = null
    private var lastUrls: Set<String> = emptySet()
    private var lastAllow: Boolean? = null

    init {
        settings.javaScriptEnabled = false
        settings.domStorageEnabled = false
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
        // Pinching works, without buttons on the page.
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        userAgent = settings.userAgentString.orEmpty()
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(AndroidColor.WHITE)
        setOnLongClickListener {
            val kind = hitTestResult.type
            val isLink = kind == HitTestResult.SRC_ANCHOR_TYPE || kind == HitTestResult.SRC_IMAGE_ANCHOR_TYPE || kind == HitTestResult.EMAIL_TYPE
            // For a picture with a link the quick answer is the picture, so the link is asked for.
            if (isLink) requestFocusNodeHref(Handler(Looper.getMainLooper()) { answer ->
                val url = answer.data.getString("url").orEmpty()
                if (HtmlSanitizer.isSafeLink(url)) onHold(url)
                true
            }.obtainMessage())
            // Anything else keeps its usual long press, which selects text.
            isLink
        }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val req = request ?: return blockedImage()
                val url = req.url?.toString().orEmpty()
                val scheme = req.url?.scheme?.lowercase()
                if (req.isForMainFrame && (scheme == "data" || scheme == "about")) return null
                if (HtmlSanitizer.isOwnPicture(url)) return null
                if (!HtmlSanitizer.isAllowedImageRequest(req.method.orEmpty(), url, allowImages, allowedUrls)) {
                    return blockedImage()
                }
                return fetchAllowedImage(url, allowedUrls) ?: blockedImage()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                // Only a tap may open a link. A page can also navigate by itself, for example
                // with a meta refresh, and that must never reach the browser.
                val url = request?.url?.toString().orEmpty()
                if (request?.hasGesture() == true && HtmlSanitizer.isSafeLink(url)) onLink(url)
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.requestLayout()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (view == null) return true
                // The key change removes this view, and onRelease destroys it once.
                onRendererGone()
                return true
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Two fingers zoom the message. The page around it would take them for scrolling.
        if (event.pointerCount > 1) parent?.requestDisallowInterceptTouchEvent(true)
        return super.onTouchEvent(event)
    }

    fun updateContent(html: String, allow: Boolean, urls: Set<String>) {
        allowImages = allow
        allowedUrls = urls
        settings.blockNetworkImage = !allow
        if (html == lastHtml && urls == lastUrls && allow == lastAllow) return
        lastHtml = html
        lastUrls = urls
        lastAllow = allow
        loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    /** Fetches one allowlisted image. Redirects must stay on allowlisted, non-tracker https URLs. */
    private fun fetchAllowedImage(startUrl: String, urls: Set<String>): WebResourceResponse? {
        var current = startUrl
        var redirects = 0
        while (true) {
            val connection = try {
                URL(current).openConnection() as? HttpsURLConnection
            } catch (_: Exception) {
                null
            } ?: return null
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "image/*")
                connection.setRequestProperty("Cache-Control", "no-cache")
                if (userAgent.isNotBlank()) connection.setRequestProperty("User-Agent", userAgent)
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                    val next = if (location.isNullOrBlank()) {
                        null
                    } else {
                        try {
                            URL(URL(current), location).toString()
                        } catch (_: Exception) {
                            null
                        }
                    }
                    val canonical = next?.let { HtmlSanitizer.canonicalImageUrl(it) }
                    if (canonical == null ||
                        !urls.contains(canonical) ||
                        HtmlSanitizer.isTrackerUrl(canonical) ||
                        redirects >= MAX_REDIRECTS
                    ) {
                        return null
                    }
                    redirects++
                    current = canonical
                } else {
                    if (code != HttpsURLConnection.HTTP_OK) return null
                    if (connection.contentLengthLong > MAX_IMAGE_BYTES) return null
                    val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
                    if (!type.startsWith("image/") || type.length <= 6) return null
                    val bytes = readLimited(connection.inputStream) ?: return null
                    return WebResourceResponse(
                        type,
                        null,
                        200,
                        "OK",
                        mapOf("Cache-Control" to "no-store"),
                        ByteArrayInputStream(bytes),
                    )
                }
            } catch (_: Exception) {
                return null
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun readLimited(input: InputStream): ByteArray? {
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (out.size() + read > MAX_IMAGE_BYTES) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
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
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        private const val MAX_REDIRECTS = 3

        private val BLOCKED_PIXEL: ByteArray by lazy {
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR4nGNgAAIAAAUAAXpeqz8AAAAASUVORK5CYII=",
                Base64.DEFAULT,
            )
        }
    }
}
