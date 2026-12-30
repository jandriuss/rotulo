package co.rotulo.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.MutableContextWrapper
import android.view.ViewGroup
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.ByteArrayInputStream

/**
 * Contenedor nativo de Rótulo. La interfaz y el motor de subtítulos son la web app
 * (assets/www), servida desde un origen https local (appassets.androidplatform.net).
 *
 * Lo nativo aporta:
 *  - /pcm/…    lectura del audio del video por partes (PcmReader), para películas largas;
 *  - aislamiento entre orígenes (COOP/COEP) para que el motor de IA use varios núcleos;
 *  - servicio en primer plano para seguir trabajando en segundo plano (WorkService).
 */
class MainActivity : ComponentActivity() {

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$HOST/assets/www/index.html"
        /** Pantalla visible en este momento (la página y el puente le hablan siempre a esta). */
        @Volatile var current: MainActivity? = null
    }

    /**
     * Una sola página para toda la vida del proceso. Si se cierra Rótulo desde «Recientes» mientras trabaja,
     * el servicio en primer plano mantiene vivo el proceso y la página sigue generando; al volver a abrir la app
     * se vuelve a mostrar ESA misma página (con su video y su avance), en vez de una nueva y vacía.
     */
    private object Keep {
        var web: WebView? = null
        var ctx: MutableContextWrapper? = null
        var fileCallback: ValueCallback<Array<Uri>>? = null
        @Volatile var sharedUri: Uri? = null
        @Volatile var sharedMime: String = "video/mp4"
        @Volatile var sharedName: String = "video.mp4"
        @Volatile var currentUri: Uri? = null
        @Volatile var currentName: String = ""
        @Volatile var currentSize: Long = -1
        /** Carpeta del video, si se abrió con el explorador de Rótulo (para ofrecer guardar ahí mismo). */
        @Volatile var currentDir: String = ""
        @Volatile var pendingPick: Uri? = null
        @Volatile var sharedLink: String? = null
        var pcm: PcmReader? = null
        /** El video abierto. Android quita el permiso del archivo cuando la pantalla se cierra; este descriptor sigue
         *  sirviendo mientras viva el proceso, así «Continuar» funciona aunque Rótulo se haya quitado de «Recientes». */
        @Volatile var videoFd: ParcelFileDescriptor? = null
    }

    /** Abre el video actual para leerlo (copia independiente que hay que cerrar). */
    fun openVideoFd(): ParcelFileDescriptor? {
        val u = currentUri ?: return null
        return try { contentResolver.openFileDescriptor(u, "r") } catch (_: Exception) { null } ?: try { Keep.videoFd?.dup() } catch (_: Exception) { null }
    }

    val web: WebView get() = Keep.web!!

    private var fileCallback: ValueCallback<Array<Uri>>?
        get() = Keep.fileCallback
        set(v) { Keep.fileCallback = v }

    // Video recibido desde "Compartir" de otra app
    var sharedUri: Uri? get() = Keep.sharedUri; set(v) { Keep.sharedUri = v }
    var sharedMime: String get() = Keep.sharedMime; set(v) { Keep.sharedMime = v }
    var sharedName: String get() = Keep.sharedName; set(v) { Keep.sharedName = v }

    // Último video abierto (para leer su audio de forma nativa)
    var currentUri: Uri? get() = Keep.currentUri; set(v) { Keep.currentUri = v }
    var currentName: String get() = Keep.currentName; set(v) { Keep.currentName = v }
    var currentSize: Long get() = Keep.currentSize; set(v) { Keep.currentSize = v }

    // Archivo que se entregará al próximo "Abrir video" (videos recién descargados)
    var pendingPick: Uri? get() = Keep.pendingPick; set(v) { Keep.pendingPick = v }
    // Enlace recibido desde "Compartir" (texto) para descargar
    var sharedLink: String? get() = Keep.sharedLink; set(v) { Keep.sharedLink = v }

    private val pcmLock get() = Keep
    private var pcm: PcmReader? get() = Keep.pcm; set(v) { Keep.pcm = v }

    private val pickFile =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val uris = WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data)
            uris?.firstOrNull()?.let { rememberVideo(it) }
            fileCallback?.onReceiveValue(uris)
            fileCallback = null
        }

    // --- Explorador de Rótulo (muestra carpetas ocultas) ---
    private val pickInFolders =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val f = res.data?.getStringExtra(FolderActivity.EXTRA_PATH)?.let { File(it) }
            val uri = if (res.resultCode == RESULT_OK && f != null) try { Saver.uriFor(this, f) } catch (_: Exception) { null } else null
            if (uri != null) {
                rememberVideo(uri)
                if (currentUri == uri) Keep.currentDir = f?.parent ?: ""
            }
            fileCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
            fileCallback = null
        }

    private fun pickWithAndroid() {
        // Sin filtro de tipo: así aparecen también los .mkv, .avi, .ts, .rmvb, etc. que algunos
        // teléfonos no marcan como "video". Rótulo decide después si puede abrirlo.
        val pick = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try { pickFile.launch(Intent.createChooser(pick, "Elegir video")) }
        catch (_: ActivityNotFoundException) { fileCallback?.onReceiveValue(null); fileCallback = null }
    }

    // --- Guardar en la carpeta que elija la persona ---
    private val saveInFolder =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val j = Saver.pending; Saver.pending = null
            val dir = res.data?.getStringExtra(FolderActivity.EXTRA_PATH)?.let { File(it) }
            if (j != null) {
                if (res.resultCode != RESULT_OK || dir == null) saved(Saver.cancelled(j))
                else {
                    val same = File(dir, j.name)
                    if (j.src == null && same.exists()) AlertDialog.Builder(this).setTitle("Ya hay un archivo con ese nombre")
                        .setMessage(j.name + "\n\nSi lo reemplazas, el anterior se pierde.")
                        .setPositiveButton("Reemplazar") { _, _ -> write(j) { p -> Saver.toFolder(applicationContext, j, same, p) } }
                        .setNegativeButton("Guardar con otro nombre") { _, _ -> write(j) { p -> Saver.toFolder(applicationContext, j, Saver.free(dir, j.name), p) } }
                        .setOnCancelListener { saved(Saver.cancelled(j)) }.show()
                    else write(j) { p -> Saver.toFolder(applicationContext, j, Saver.free(dir, j.name), p) }
                }
            }
        }

    private val saveAsDocument =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val j = Saver.pending; Saver.pending = null
            val dest = res.data?.data
            if (j != null) {
                if (res.resultCode != RESULT_OK || dest == null) saved(Saver.cancelled(j))
                else {
                    try { contentResolver.takePersistableUriPermission(dest, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
                    write(j) { p -> Saver.toDocument(applicationContext, j, dest, p) }
                }
            }
        }

    private fun saved(o: JSONObject) { if (o.optBoolean("ok")) Downloader.moved(o.optString("id"), o.optString("uri"), o.optString("where")); current?.pushJs("__saved", o.toString()) }
    private fun write(j: Saver.Job, work: ((Int) -> Unit) -> JSONObject) {
        val app = applicationContext
        WorkService.acquire(app, "Guardando " + j.name)     // un video grande puede tardar: que Android no corte la copia
        Thread({
            try { saved(work { pc -> current?.pushJs("__saved", JSONObject().put("id", j.id).put("progress", pc).toString()) }) }
            finally { WorkService.release(app) }
        }, "guardar").start()
    }

    /** Pregunta dónde guardar. Con el permiso de archivos se usa el explorador propio (ve carpetas ocultas); sin él, el de Android. */
    fun saveAs(j: Saver.Job) = runOnUiThread {
        Saver.pending?.let { saved(Saver.cancelled(it)) }
        Saver.pending = j
        if (!FolderActivity.canUse() || FolderActivity.allowed()) chooseFolder(FolderActivity.allowed())
        else AlertDialog.Builder(this).setTitle("¿Dónde lo guardo?")
            .setItems(arrayOf("Elegir una carpeta", "En una carpeta oculta (pide un permiso)")) { _, i -> chooseFolder(i == 1) }
            .setOnCancelListener { Saver.pending = null; saved(Saver.cancelled(j)) }.show()
    }

    private fun chooseFolder(own: Boolean) {
        val j = Saver.pending ?: return
        try {
            if (own)
                saveInFolder.launch(Intent(this, FolderActivity::class.java).putExtra(FolderActivity.EXTRA_MODE, "dir").putExtra(FolderActivity.EXTRA_START, Keep.currentDir))
            else saveAsDocument.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(j.mime).putExtra(Intent.EXTRA_TITLE, j.name))
        } catch (_: ActivityNotFoundException) { Saver.pending = null; saved(JSONObject().put("id", j.id).put("ok", false).put("err", "este celular no tiene selector de carpetas")) }
    }

    private val browser =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) web.evaluateJavascript("window.showTab && showTab('dl')", null)
        }

    fun openBrowser(url: String) {
        runOnUiThread { browser.launch(Intent(this, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, url)) }
    }

    fun pushJs(fn: String, arg: String) {
        runOnUiThread { try { web.evaluateJavascript("window.$fn && window.$fn($arg)", null) } catch (_: Exception) { } }
    }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readShareIntent(intent)

        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", IsolatedHandler(WebViewAssetLoader.AssetsPathHandler(this)))
            .addPathHandler("/shared/", SharedVideoHandler())
            .addPathHandler("/pcm/", PcmHandler())
            .addPathHandler("/ff/", FfHandler())
            .build()

        current = this
        val reused = Keep.web != null
        if (reused) {
            // La página sigue viva (y quizá trabajando): se pasa a esta pantalla
            (Keep.web!!.parent as? ViewGroup)?.removeView(Keep.web)
            Keep.ctx?.baseContext = this
        } else {
            Keep.ctx = MutableContextWrapper(this)
            Keep.web = KeepAliveWebView(Keep.ctx!!)
        }
        setContentView(web)

        if (!reused) {
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = false
            }
            // Que el motor de IA no pierda prioridad cuando la app no está visible
            web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            web.addJavascriptInterface(RotuloBridge(this), "RotuloAndroid")
        }
        Downloader.listener = { o -> current?.pushJs("__dlEvent", o.toString()) }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? {
                val u = request.url
                // Copia MP4 hecha por FFmpeg nativo: se sirve por partes (Range) para que el
                // reproductor la lea sin cargarla completa en memoria
                // Video ORIGINAL servido por partes desde su URI (sin copiarlo): para archivos grandes
                if (u.host == HOST && (u.path ?: "").startsWith("/ff/src/")) {
                    return streamUri(request.requestHeaders)
                }
                if (u.host == HOST && (u.path ?: "").startsWith("/ff/stream/")) {
                    val name = (u.lastPathSegment ?: return null).replace("..", "")
                    return streamFile(File(NativeFfmpeg.outDir(this@MainActivity), name), request.requestHeaders)
                }
                return loader.shouldInterceptRequest(u)
            }

            // Si el motor de la página se cae (casi siempre por falta de memoria) la app no se cierra:
            // se crea una página nueva y lo hecho sigue guardado para continuar
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                CrashInfo.note(this@MainActivity, if (detail.didCrash()) "la página falló y se reinició"
                    else "Android cerró la página por falta de memoria; se reinició")
                try { (view.parent as? ViewGroup)?.removeView(view) } catch (_: Exception) { }
                try { view.destroy() } catch (_: Exception) { }
                if (Keep.web === view) {
                    Keep.web = null
                    // El trabajo que coordinaba esa página ya no existe: se sueltan los motores (el de lenguaje ocupa
                    // unos 2 GB), el audio y el aviso «está trabajando», que si no quedaba puesto gastando batería
                    WhisperNative.cancel(); WhisperNative.llmCancel(); WhisperNative.llmRelease()
                    Thread { synchronized(pcmLock) { try { pcm?.close() } catch (_: Exception) { }; pcm = null } }.start()
                    WorkService.resetPage(applicationContext)
                    CrashInfo.rotateLog(applicationContext)
                }
                if (current === this@MainActivity && !isDestroyed) runOnUiThread { recreate() }
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == HOST) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, url)) } catch (_: ActivityNotFoundException) { }
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                // Video recién descargado: se entrega directo, sin abrir el selector
                pendingPick?.let { uri ->
                    pendingPick = null
                    rememberVideo(uri)
                    callback.onReceiveValue(arrayOf(uri))
                    return true
                }
                fileCallback = callback
                if (!FolderActivity.canUse()) { pickWithAndroid(); return true }
                AlertDialog.Builder(this@MainActivity).setTitle("¿Dónde está el archivo?")
                    .setItems(arrayOf("Galería o archivos", "Todas las carpetas (también las ocultas)")) { _, i ->
                        if (i == 0) pickWithAndroid()
                        else pickInFolders.launch(Intent(this@MainActivity, FolderActivity::class.java).putExtra(FolderActivity.EXTRA_MODE, "open"))
                    }
                    .setOnCancelListener { fileCallback?.onReceiveValue(null); fileCallback = null }
                    .show()
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this) {
            if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
        }

        if (!reused) web.loadUrl(START_URL)
        else sharedLink?.let { l -> sharedLink = null; pushJs("__rotuloLink", JSONObject.quote(l)) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (readShareIntent(intent)) {
            web.evaluateJavascript("window.__rotuloShared && window.__rotuloShared()", null)
        }
        sharedLink?.let { l -> sharedLink = null; pushJs("__rotuloLink", JSONObject.quote(l)) }
    }

    override fun onDestroy() {
        // La página NO se destruye: queda viva (el trabajo sigue) y se mostrará al volver a abrir la app
        // (no se quita de la vista aquí: así se comportaba antes y la página seguía trabajando; se mueve al reabrir)
        if (current === this) current = null
        super.onDestroy()
    }

    fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runOnUiThread { askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    private fun rememberVideo(uri: Uri) {
        var name = ""; var size = -1L
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0) ?: ""
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        } catch (_: Exception) { }
        // Un archivo de subtítulos (.srt/.vtt) no reemplaza al video abierto: la página lo importa
        if (Regex("(?i)\\.(srt|vtt|ass|ssa|sub)$").containsMatchIn(name)) return
        currentUri = uri; Keep.currentDir = ""
        currentName = name; currentSize = size
        val old = Keep.videoFd
        Keep.videoFd = try { contentResolver.openFileDescriptor(uri, "r") } catch (_: Exception) { null }
        try { old?.close() } catch (_: Exception) { }
    }

    /** Guarda la referencia del video compartido; devuelve true si había uno. */
    private fun readShareIntent(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_SEND) return false
        val type = intent.type ?: return false
        if (type.startsWith("text/")) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return false
            sharedLink = Regex("https?://\\S+").find(text)?.value
            return false
        }
        if (!type.startsWith("video/")) return false
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (uri == null) return false
        sharedUri = uri
        sharedMime = contentResolver.getType(uri) ?: type
        rememberVideo(uri)
        sharedName = currentName.ifBlank { "video.mp4" }
        return true
    }

    /** Respuestas JSON / binarias para los PathHandler. */
    private fun json(o: JSONObject) =
        WebResourceResponse("application/json", "utf-8", ByteArrayInputStream(o.toString().toByteArray()))
            .apply { responseHeaders = mapOf("Cache-Control" to "no-store") }

    /**
     * Agrega las cabeceras de aislamiento (COOP/COEP) para habilitar SharedArrayBuffer y los
     * hilos del motor de IA, y corrige el tipo MIME de .mjs y .wasm.
     */
    private class IsolatedHandler(private val inner: WebViewAssetLoader.PathHandler) : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val r = inner.handle(path) ?: return null
            when {
                path.endsWith(".mjs") || path.endsWith(".js") -> r.mimeType = "text/javascript"
                path.endsWith(".wasm") -> r.mimeType = "application/wasm"
                path.endsWith(".webmanifest") -> r.mimeType = "application/manifest+json"
            }
            r.responseHeaders = (r.responseHeaders ?: emptyMap()) + mapOf(
                "Cross-Origin-Opener-Policy" to "same-origin",
                "Cross-Origin-Embedder-Policy" to "credentialless",
                "Cross-Origin-Resource-Policy" to "same-origin"
            )
            return r
        }
    }

    /** Sirve el video compartido en https://appassets.androidplatform.net/shared/video */
    private inner class SharedVideoHandler : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val uri = sharedUri ?: return null
            return try {
                val stream = contentResolver.openInputStream(uri) ?: return null
                WebResourceResponse(sharedMime, null, stream)
            } catch (_: Exception) { null }
        }
    }

    /**
     * Audio por partes para el motor de subtítulos:
     *   /pcm/open/<ms>   abre el video actual desde esa posición → JSON
     *   /pcm/next/<n>    hasta n muestras int16 little-endian a 16 kHz (vacío = fin)
     *   /pcm/close       libera el decodificador
     */
    private inner class PcmHandler : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val parts = path.trim('/').split('/')
            return try {
                when (parts.getOrNull(0)) {
                    "open" -> synchronized(pcmLock) {
                        pcm?.close(); pcm = null
                        val uri = currentUri ?: return json(JSONObject().put("ok", false).put("error", "no hay video abierto"))
                        val r = PcmReader(this@MainActivity, uri, parts.getOrNull(1)?.toLongOrNull() ?: 0L, parts.getOrNull(2)?.toLongOrNull() ?: 0L) { openVideoFd() }
                        pcm = r
                        json(JSONObject().put("ok", true).put("startSec", r.startSec).put("rate", r.srcRate)
                            .put("channels", r.channels).put("mime", r.mime).put("durationSec", r.durationUs / 1e6)
                            .put("reader", r.label).put("note", r.takeNote()))
                    }
                    "next" -> synchronized(pcmLock) {
                        val r = pcm ?: return json(JSONObject().put("ok", false).put("error", "audio no abierto"))
                        val n = (parts.getOrNull(1)?.toIntOrNull() ?: 16000).coerceIn(1, 16000 * 120)
                        val s = r.read(n)
                        val bytes = ByteArray(s.size * 2)
                        for (i in s.indices) {
                            val v = s[i].toInt()
                            bytes[2 * i] = (v and 0xff).toByte()
                            bytes[2 * i + 1] = ((v shr 8) and 0xff).toByte()
                        }
                        val note = r.takeNote()
                        WebResourceResponse("application/octet-stream", null, ByteArrayInputStream(bytes))
                            .apply { responseHeaders = mutableMapOf("Cache-Control" to "no-store").also { h ->
                                if (note.isNotEmpty()) h["X-Rotulo-Note"] = java.net.URLEncoder.encode(note, "UTF-8")
                                if (r.ended.isNotEmpty()) h["X-Rotulo-End"] = r.ended   // «file»: se acabó el archivo de verdad
                            } }
                    }
                    "close" -> synchronized(pcmLock) {
                        pcm?.close(); pcm = null
                        json(JSONObject().put("ok", true))
                    }
                    else -> null
                }
            } catch (e: Exception) {
                synchronized(pcmLock) { try { pcm?.close() } catch (_: Exception) { }; pcm = null }
                json(JSONObject().put("ok", false).put("error", e.message ?: e.toString()))
            }
        }
    }

    /**
     * FFmpeg nativo para la web:
     *   /ff/pcm/<inicioMs>/<duraciónMs>  audio del video actual (s16le 16 kHz mono)
     *   /ff/out/<nombre>                 archivo producido por un trabajo (proxy, imagen, etc.)
     */
    private inner class FfHandler : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse? {
            val parts = path.trim('/').split('/')
            return try {
                when (parts.getOrNull(0)) {
                    "pcm" -> {
                        val uri = currentUri ?: return null
                        val bytes = NativeFfmpeg.pcm(this@MainActivity, uri, parts[1].toLong(), parts[2].toLong())
                        WebResourceResponse("application/octet-stream", null, ByteArrayInputStream(bytes))
                            .apply { responseHeaders = mapOf("Cache-Control" to "no-store", "X-Rc" to NativeFfmpeg.lastPcmRc.toString()) }
                    }
                    "probe" -> {
                        val uri = currentUri ?: return json(JSONObject().put("ok", false).put("error", "no hay video abierto"))
                        json(NativeMedia.probe(this@MainActivity, uri))
                    }
                    "out" -> {
                        val name = parts.getOrNull(1)?.replace("..", "") ?: return null
                        val f = File(NativeFfmpeg.outDir(this@MainActivity), name)
                        if (!f.exists()) return null
                        val mime = when (f.extension.lowercase()) {
                            "mp4" -> "video/mp4"; "jpg" -> "image/jpeg"; "png" -> "image/png"; else -> "application/octet-stream"
                        }
                        WebResourceResponse(mime, null, FileInputStream(f)).apply { responseHeaders = mapOf("Cache-Control" to "no-store") }
                    }
                    else -> null
                }
            } catch (e: Exception) { null }
        }
    }

    private fun streamUri(headers: Map<String, String>?): WebResourceResponse? {
        val uri = currentUri ?: return null
        val pfd = openVideoFd() ?: return null
        val len = pfd.statSize
        if (len <= 0) { pfd.close(); return null }
        val range = headers?.entries?.firstOrNull { it.key.equals("Range", true) }?.value
        var start = 0L
        var end = len - 1
        if (range != null) {
            Regex("bytes=(\\d*)-(\\d*)").find(range)?.let { m ->
                if (m.groupValues[1].isNotEmpty()) start = m.groupValues[1].toLong()
                if (m.groupValues[2].isNotEmpty()) end = minOf(m.groupValues[2].toLong(), len - 1)
            }
        }
        if (start > end || start >= len) start = 0
        val count = end - start + 1
        val fis = java.io.FileInputStream(pfd.fileDescriptor)
        fis.channel.position(start)
        val body = object : InputStream() {
            var left = count
            override fun read(): Int {
                if (left <= 0) return -1
                val b = fis.read(); if (b >= 0) left--; return b
            }
            override fun read(b: ByteArray, off: Int, l: Int): Int {
                if (left <= 0) return -1
                val n = fis.read(b, off, minOf(l.toLong(), left).toInt()); if (n > 0) left -= n; return n
            }
            override fun close() { try { fis.close() } catch (_: Exception) { }; try { pfd.close() } catch (_: Exception) { } }
        }
        val mime = (try { contentResolver.getType(uri) } catch (_: Exception) { null })?.takeIf { it.startsWith("video/") } ?: "video/mp4"
        val h = mutableMapOf(
            "Accept-Ranges" to "bytes", "Content-Length" to count.toString(),
            "Cache-Control" to "no-store", "Cross-Origin-Resource-Policy" to "same-origin"
        )
        return if (range != null) {
            h["Content-Range"] = "bytes $start-$end/$len"
            WebResourceResponse(mime, null, 206, "Partial Content", h, body)
        } else WebResourceResponse(mime, null, 200, "OK", h, body)
    }

    private fun streamFile(f: File, headers: Map<String, String>?): WebResourceResponse? {
        if (!f.exists()) return null
        val len = f.length()
        val range = headers?.entries?.firstOrNull { it.key.equals("Range", true) }?.value
        var start = 0L
        var end = len - 1
        if (range != null) {
            Regex("bytes=(\\d*)-(\\d*)").find(range)?.let { m ->
                if (m.groupValues[1].isNotEmpty()) start = m.groupValues[1].toLong()
                if (m.groupValues[2].isNotEmpty()) end = minOf(m.groupValues[2].toLong(), len - 1)
            }
        }
        if (start > end || start >= len) start = 0
        val count = end - start + 1
        val raf = RandomAccessFile(f, "r").apply { seek(start) }
        val body = object : InputStream() {
            var left = count
            override fun read(): Int {
                if (left <= 0) return -1
                val b = raf.read(); if (b >= 0) left--; return b
            }
            override fun read(b: ByteArray, off: Int, l: Int): Int {
                if (left <= 0) return -1
                val n = raf.read(b, off, minOf(l.toLong(), left).toInt()); if (n > 0) left -= n; return n
            }
            override fun close() { raf.close() }
        }
        val h = mutableMapOf(
            "Accept-Ranges" to "bytes", "Content-Length" to count.toString(),
            "Cache-Control" to "no-store", "Cross-Origin-Resource-Policy" to "same-origin"
        )
        return if (range != null) {
            h["Content-Range"] = "bytes $start-$end/$len"
            WebResourceResponse("video/mp4", null, 206, "Partial Content", h, body)
        } else WebResourceResponse("video/mp4", null, 200, "OK", h, body)
    }
}
