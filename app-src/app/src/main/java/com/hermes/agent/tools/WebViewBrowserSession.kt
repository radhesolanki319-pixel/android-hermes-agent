package com.hermes.agent.tools

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// WebViewBrowserSession — BrowserSession ka asal Android implementation.
//
// Ek in-app WebView hi "browser" hai: navigate loadUrl se, snapshot ek
// JS se jo DOM ko ghoom kar interactive elements ko data-hermes-ref
// (e1, e2...) deta hai aur accessibility-tree jaisa text banata hai —
// asal agent-browser snapshot ki tarah. Click/type/scroll/press sab
// usi ref se JS ke zariye asal page par hote hain. Console messages
// WebChromeClient se, native dialogs bhi WebChromeClient se pakde
// jate hain (JsResult rok kar rakha jata hai, browser_dialog tool ke
// jawab tak — asal CDP supervisor ki tarah).
//
// Saare WebView kaam main thread par hote hain aur ek Mutex se
// kram-bandh hain (ek samay me ek hi page operation).

class WebViewBrowserSession(
    private val contextProvider: () -> Context
) : BrowserSession {

    private val mutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var pageOpen: Boolean = false

    private val consoleBuffer = ArrayList<BrowserConsoleEntry>()
    private val errorBuffer = ArrayList<String>()
    private val dialogCounter = AtomicInteger(0)

    private class PendingDialog(
        val info: BrowserDialogInfo,
        val jsResult: JsResult?,
        val promptResult: JsPromptResult?
    )

    private val pendingDialogMap = LinkedHashMap<String, PendingDialog>()

    // Navigation intezaar ke liye one-shot callback (Mutex ke kaaran ek samay me ek hi).
    @Volatile
    private var navContinuation: ((Result<Unit>) -> Unit)? = null

    @Volatile
    private var lastNavError: String? = null

    override val hasPage: Boolean
        get() = pageOpen

    override fun currentUrl(): String? = webView?.url

    // -- WebView banana ------------------------------------------------------

    private fun requireWebView(): WebView {
        webView?.let { return it }
        val created = WebView(contextProvider())
        created.settings.apply {
            @SuppressLint("SetJavaScriptEnabled")
            javaScriptEnabled = true
            domStorageEnabled = true
            setSupportZoom(false)
        }
        created.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageOpen = true
                navContinuation?.invoke(Result.success(Unit))
                navContinuation = null
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    lastNavError = error?.description?.toString() ?: "page load error"
                    navContinuation?.invoke(Result.failure(BrowserSessionException("Navigation failed: $lastNavError")))
                    navContinuation = null
                }
            }
        }
        created.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    val entry = BrowserConsoleEntry(
                        type = consoleMessage.messageLevel().name.lowercase(),
                        text = consoleMessage.message() ?: ""
                    )
                    synchronized(consoleBuffer) {
                        consoleBuffer.add(entry)
                        if (consoleBuffer.size > 500) consoleBuffer.removeAt(0)
                        if (entry.type == "error") {
                            errorBuffer.add(entry.text)
                            if (errorBuffer.size > 200) errorBuffer.removeAt(0)
                        }
                    }
                }
                return true
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                registerDialog("alert", message ?: "", "", result, null)
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                registerDialog("confirm", message ?: "", "", result, null)
                return true
            }

            override fun onJsPrompt(
                view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?
            ): Boolean {
                registerDialog("prompt", message ?: "", defaultValue ?: "", null, result)
                return true
            }
        }
        webView = created
        return created
    }

    private fun registerDialog(type: String, message: String, defaultText: String, js: JsResult?, prompt: JsPromptResult?) {
        val id = "dlg-" + dialogCounter.incrementAndGet()
        val info = BrowserDialogInfo(id = id, type = type, message = message, defaultText = defaultText)
        synchronized(pendingDialogMap) {
            pendingDialogMap[id] = PendingDialog(info, js, prompt)
        }
    }

    private suspend fun <T> onMain(block: (WebView) -> T): T = withContext(Dispatchers.Main) {
        block(requireWebView())
    }

    private fun requirePage() {
        if (!pageOpen) throw BrowserSessionException("No page is open. Call browser_navigate first.")
    }

    // -- JS chalana ----------------------------------------------------------

    private suspend fun evalRaw(js: String): String? {
        val wv = onMain { it }
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                wv.evaluateJavascript(js) { value ->
                    if (cont.isActive) cont.resume(value)
                }
            }
        }
    }

    /** JS expression chalao; natija JSON-string ke roop me mile toh use kholo. */
    private suspend fun evalStringExpr(js: String): String? {
        val raw = evalRaw(js) ?: return null
        if (raw == "null") return null
        return try {
            val el = Json.parseToJsonElement(raw)
            (el as? JsonPrimitive)?.contentOrNull ?: raw
        } catch (e: Exception) {
            raw
        }
    }

    override suspend fun evalJson(expression: String): JsonElement? = mutex.withLock {
        requirePage()
        val quoted = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(expression))
        val js = "(function(){try{var r=eval($quoted);return JSON.stringify(r===undefined?null:r);}" +
            "catch(e){return JSON.stringify({__hermes_error:String(e&&e.message||e)});}})()"
        val inner = evalStringExpr(js) ?: return@withLock null
        val parsed = try {
            Json.parseToJsonElement(inner)
        } catch (e: Exception) {
            return@withLock JsonPrimitive(inner)
        }
        val obj = parsed as? JsonObject
        val err = obj?.get("__hermes_error") as? JsonPrimitive
        if (err != null) {
            throw BrowserSessionException("JavaScript error: ${err.contentOrNull ?: "unknown error"}")
        }
        parsed
    }

    // -- Session operations ----------------------------------------------------

    override suspend fun navigate(url: String): BrowserPageInfo = mutex.withLock {
        lastNavError = null
        val wv = onMain { it }
        val finished = withTimeoutOrNull(NAV_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { cont ->
                navContinuation = { result ->
                    if (cont.isActive) {
                        result.fold(
                            onSuccess = { cont.resume(Unit) },
                            onFailure = { cont.resumeWithException(it) }
                        )
                    }
                }
                mainHandler.post { wv.loadUrl(url) }
            }
        }
        if (finished == null) {
            navContinuation = null
            throw BrowserSessionException("Navigation timed out after ${NAV_TIMEOUT_MS / 1000}s: $url")
        }
        val title = evalStringExpr("document.title") ?: ""
        BrowserPageInfo(url = withContext(Dispatchers.Main) { wv.url } ?: url, title = title)
    }

    override suspend fun snapshot(full: Boolean): BrowserSnapshotData = mutex.withLock {
        requirePage()
        val raw = evalStringExpr(snapshotJs(full))
            ?: throw BrowserSessionException("Failed to get snapshot")
        val obj = try {
            Json.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            throw BrowserSessionException("Failed to parse snapshot data")
        }
        val text = (obj["snapshot"] as? JsonPrimitive)?.contentOrNull ?: ""
        val count = (obj["count"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
        BrowserSnapshotData(text = text, elementCount = count)
    }

    override suspend fun click(ref: String): Unit = mutex.withLock {
        requirePage()
        val outcome = evalStringExpr(refActionJs(ref))
        if (outcome != "ok") {
            throw BrowserSessionException("Failed to click @$ref: element not found on the current page")
        }
    }

    override suspend fun type(ref: String, text: String): Unit = mutex.withLock {
        requirePage()
        val outcome = evalStringExpr(typeJs(ref, text))
        if (outcome != "ok") {
            throw BrowserSessionException("Failed to type into @$ref: element not found on the current page")
        }
    }

    override suspend fun scroll(direction: String): Unit = mutex.withLock {
        requirePage()
        val px = if (direction == "up") -SCROLL_PIXELS else SCROLL_PIXELS
        evalRaw("window.scrollBy(0, $px)")
    }

    override suspend fun back(): String = mutex.withLock {
        requirePage()
        val wv = onMain { it }
        val canGo = withContext(Dispatchers.Main) { wv.canGoBack() }
        if (!canGo) throw BrowserSessionException("Failed to go back: no previous page in history")
        val finished = withTimeoutOrNull(NAV_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { cont ->
                navContinuation = { result ->
                    if (cont.isActive) {
                        result.fold(
                            onSuccess = { cont.resume(Unit) },
                            onFailure = { cont.resumeWithException(it) }
                        )
                    }
                }
                mainHandler.post { wv.goBack() }
            }
        }
        if (finished == null) {
            navContinuation = null
            throw BrowserSessionException("Going back timed out")
        }
        withContext(Dispatchers.Main) { wv.url } ?: ""
    }

    override suspend fun press(key: String): Unit = mutex.withLock {
        requirePage()
        evalRaw(pressJs(key))
    }

    override suspend fun consoleEntries(clear: Boolean): List<BrowserConsoleEntry> {
        requirePage()
        return synchronized(consoleBuffer) {
            val out = ArrayList(consoleBuffer)
            if (clear) consoleBuffer.clear()
            out
        }
    }

    override suspend fun jsErrors(clear: Boolean): List<String> {
        requirePage()
        return synchronized(errorBuffer) {
            val out = ArrayList(errorBuffer)
            if (clear) errorBuffer.clear()
            out
        }
    }

    override suspend fun images(): List<BrowserImageInfo> = mutex.withLock {
        requirePage()
        val raw = evalStringExpr(IMAGES_JS) ?: return@withLock emptyList()
        val arr = try {
            Json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonArray
        } catch (e: Exception) {
            null
        } ?: return@withLock emptyList()
        arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val src = (o["src"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            BrowserImageInfo(
                src = src,
                alt = (o["alt"] as? JsonPrimitive)?.contentOrNull ?: "",
                width = (o["width"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0,
                height = (o["height"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: 0
            )
        }
    }

    override suspend fun screenshotPng(annotate: Boolean): ByteArray? = mutex.withLock {
        requirePage()
        var rects: List<Triple<String, Float, Float>> = emptyList()
        if (annotate) {
            val raw = evalStringExpr(REF_RECTS_JS)
            if (raw != null) {
                try {
                    val arr = Json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonArray
                    rects = arr?.mapNotNull { el ->
                        val o = el as? JsonObject ?: return@mapNotNull null
                        val r = (o["ref"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                        val x = (o["x"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull() ?: return@mapNotNull null
                        val y = (o["y"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull() ?: return@mapNotNull null
                        Triple(r, x, y)
                    } ?: emptyList()
                } catch (e: Exception) {
                    rects = emptyList()
                }
            }
        }
        withContext(Dispatchers.Main) {
            val wv = requireWebView()
            val width = wv.width
            val height = wv.height
            if (width <= 0 || height <= 0) return@withContext null
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            wv.draw(canvas)
            if (annotate && rects.isNotEmpty()) {
                val paint = Paint().apply {
                    color = Color.RED
                    textSize = 28f
                    isAntiAlias = true
                    style = Paint.Style.FILL
                }
                val bg = Paint().apply { color = Color.YELLOW; style = Paint.Style.FILL }
                for ((ref, x, y) in rects) {
                    val label = ref.removePrefix("e")
                    val tx = x.coerceIn(0f, (width - 40).toFloat())
                    val ty = (y + 24f).coerceIn(28f, height.toFloat())
                    canvas.drawRect(tx, ty - 26f, tx + 12f + label.length * 17f, ty + 6f, bg)
                    canvas.drawText(label, tx + 6f, ty, paint)
                }
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    override fun pendingDialogs(): List<BrowserDialogInfo> = synchronized(pendingDialogMap) {
        pendingDialogMap.values.map { it.info }
    }

    override suspend fun respondDialog(dialogId: String?, accept: Boolean, promptText: String?): BrowserDialogInfo {
        val pending = synchronized(pendingDialogMap) {
            val key = dialogId ?: pendingDialogMap.keys.firstOrNull()
            ?: throw BrowserSessionException("No dialog is currently open on this page.")
            if (dialogId != null && !pendingDialogMap.containsKey(dialogId)) {
                throw BrowserSessionException("No dialog with id $dialogId is open.")
            }
            pendingDialogMap.remove(key)
        } ?: throw BrowserSessionException("No dialog is currently open on this page.")
        withContext(Dispatchers.Main) {
            when {
                pending.promptResult != null -> {
                    if (accept) pending.promptResult.confirm(promptText ?: pending.info.defaultText)
                    else pending.promptResult.cancel()
                }
                pending.jsResult != null -> {
                    if (accept) pending.jsResult.confirm() else pending.jsResult.cancel()
                }
            }
        }
        return pending.info
    }

    // -- JS tukde ---------------------------------------------------------------

    private fun snapshotJs(full: Boolean): String = """
        (function(){
          function vis(el){ try { var s = getComputedStyle(el); if (s.display === 'none' || s.visibility === 'hidden') return false; var r = el.getBoundingClientRect(); return r.width > 0 || r.height > 0; } catch(e){ return false; } }
          function txt(el){ return (el.innerText || '').replace(/\s+/g, ' ').trim(); }
          function roleOf(el){
            var t = el.tagName.toLowerCase();
            if (t === 'a') return 'link';
            if (t === 'button') return 'button';
            if (t === 'select') return 'combobox';
            if (t === 'textarea') return 'textbox';
            if (t === 'input') {
              var ty = (el.getAttribute('type') || 'text').toLowerCase();
              if (ty === 'checkbox') return 'checkbox';
              if (ty === 'radio') return 'radio';
              if (ty === 'submit' || ty === 'button' || ty === 'reset') return 'button';
              return 'textbox';
            }
            return el.getAttribute('role') || 'generic';
          }
          function nameOf(el){
            var v = el.getAttribute('aria-label') || '';
            if (!v) v = txt(el);
            if (!v) v = el.value || '';
            if (!v) v = el.getAttribute('placeholder') || '';
            if (!v) v = el.getAttribute('name') || '';
            return v.slice(0, 100);
          }
          var SEL = 'a[href],button,input,select,textarea,[role=button],[role=link],[role=checkbox],[role=radio],[role=tab],[role=menuitem],[contenteditable=true],[onclick]';
          var els = document.querySelectorAll(SEL);
          var lines = []; var count = 0;
          for (var i = 0; i < els.length; i++) {
            var el = els[i];
            if (!vis(el)) continue;
            count++;
            var r = 'e' + count;
            el.setAttribute('data-hermes-ref', r);
            var line = '- ' + roleOf(el);
            var nm = nameOf(el);
            if (nm) line += ' "' + nm + '"';
            line += ' [ref=' + r + ']';
            if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT') {
              var val = el.value || '';
              if (val) {
                if ((el.getAttribute('type') || '') === 'password') line += ': ********';
                else line += ': ' + String(val).slice(0, 60);
              }
            }
            lines.push(line);
          }
          var out = lines.join('\n');
          if (${if (full) "true" else "false"}) {
            var bodyText = document.body ? document.body.innerText : '';
            out = out + '\n\n--- Page text ---\n' + bodyText.slice(0, 20000);
          }
          return JSON.stringify({snapshot: out, count: count});
        })()
    """.trimIndent()

    private fun refSelector(ref: String): String {
        val quotedRef = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(ref))
        return "'[data-hermes-ref=\"' + $quotedRef + '\"]'"
    }

    private fun refActionJs(ref: String): String {
        return "(function(){var el=document.querySelector(${refSelector(ref)});" +
            "if(!el)return 'not_found';el.scrollIntoView({block:'center'});el.click();return 'ok';})()"
    }

    private fun typeJs(ref: String, text: String): String {
        val quotedText = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(text))
        return "(function(){var el=document.querySelector(${refSelector(ref)});" +
            "if(!el)return 'not_found';el.focus();" +
            "if(el.isContentEditable){el.textContent=$quotedText;}" +
            "else{var proto=el instanceof HTMLTextAreaElement?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;" +
            "var setter=Object.getOwnPropertyDescriptor(proto,'value');" +
            "if(setter&&setter.set){setter.set.call(el,$quotedText);}else{el.value=$quotedText;}}" +
            "el.dispatchEvent(new Event('input',{bubbles:true}));" +
            "el.dispatchEvent(new Event('change',{bubbles:true}));return 'ok';})()"
    }

    private fun pressJs(key: String): String {
        val quotedKey = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(key))
        return "(function(){var k=$quotedKey;var target=document.activeElement||document.body;" +
            "var opts={key:k,code:k,bubbles:true,cancelable:true};" +
            "target.dispatchEvent(new KeyboardEvent('keydown',opts));" +
            "target.dispatchEvent(new KeyboardEvent('keypress',opts));" +
            "target.dispatchEvent(new KeyboardEvent('keyup',opts));return 'ok';})()"
    }

    companion object {
        private const val NAV_TIMEOUT_MS: Long = 30000L
        private const val SCROLL_PIXELS: Int = 500

        // Asal _GET_IMAGES_JS ke barabar: src, alt, natural size; data: URI nahi.
        private const val IMAGES_JS: String =
            "JSON.stringify(Array.from(document.images).map(function(i){" +
                "return {src: i.currentSrc || i.src || '', alt: i.alt || '', " +
                "width: i.naturalWidth || 0, height: i.naturalHeight || 0};})" +
                ".filter(function(i){ return i.src && i.src.indexOf('data:') !== 0; }))"

        private const val REF_RECTS_JS: String =
            "JSON.stringify(Array.from(document.querySelectorAll('[data-hermes-ref]')).map(function(el){" +
                "var r = el.getBoundingClientRect();" +
                "return {ref: el.getAttribute('data-hermes-ref'), x: Math.round(r.left), y: Math.round(r.top)};}))"
    }
}
