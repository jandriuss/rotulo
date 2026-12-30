package co.rotulo.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.provider.MediaStore
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.io.OutputStream

/**
 * Puente JavaScript ↔ Android (window.RotuloAndroid).
 * El video exportado llega por partes en Base64 y se escribe directamente
 * en la Galería (Movies/Rotulo) mediante MediaStore, sin permisos extra.
 */
class RotuloBridge(first: MainActivity) {
    // Siempre la pantalla visible: la página sobrevive cuando Rótulo se cierra y se vuelve a abrir
    private val firstActivity = first
    private val activity: MainActivity get() = MainActivity.current ?: firstActivity


    private var out: OutputStream? = null
    private var uri: Uri? = null

    @JavascriptInterface
    fun begin(name: String, mime: String): Boolean {
        abort()
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, safeName(name))
                put(MediaStore.Video.Media.MIME_TYPE, if (mime.startsWith("video/")) mime else "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Rotulo")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val u = activity.contentResolver.insert(collection, values) ?: return false
            uri = u
            out = activity.contentResolver.openOutputStream(u)
            out != null
        } catch (_: Exception) {
            abort(); false
        }
    }

    @JavascriptInterface
    fun append(chunkB64: String): Boolean = try {
        out?.write(Base64.decode(chunkB64, Base64.DEFAULT)); out != null
    } catch (_: Exception) { false }

    @JavascriptInterface
    fun end(): String {
        val u = uri ?: return ""
        return try {
            out?.flush(); out?.close(); out = null
            val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            activity.contentResolver.update(u, values, null, null)
            uri = null
            u.toString()
        } catch (_: Exception) {
            abort(); ""
        }
    }

    @JavascriptInterface
    fun abort() {
        try { out?.close() } catch (_: Exception) { }
        out = null
        uri?.let { try { activity.contentResolver.delete(it, null, null) } catch (_: Exception) { } }
        uri = null
    }

    @JavascriptInterface
    fun share(uriStr: String, mime: String) {
        if (uriStr.isBlank()) return
        activity.runOnUiThread {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = if (mime.startsWith("video/")) mime else "video/*"
                putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(send, "Compartir video"))
        }
    }

    @JavascriptInterface
    fun keepScreenOn(on: Boolean) {
        activity.runOnUiThread {
            if (on) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    /** Guarda un archivo de texto (subtítulos .srt) en Descargas/Rotulo. Devuelve la URI o "". */
    @JavascriptInterface
    fun saveText(name: String, content: String): String = try {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName(name))
            put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Rotulo")
        }
        val u = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (u == null) "" else {
            val os = activity.contentResolver.openOutputStream(u)
            if (os == null) "" else {
                os.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                u.toString()
            }
        }
    } catch (_: Exception) { "" }

    /** Guarda un .srt en la carpeta que elija la persona. La respuesta llega a window.__saved. */
    @JavascriptInterface
    fun saveTextAs(id: String, name: String, content: String) =
        activity.saveAs(Saver.Job(id, safeName(name), "application/x-subrip", content, null))

    /** Mueve a otra carpeta un video que Rótulo ya guardó en la Galería. */
    @JavascriptInterface
    fun moveAs(id: String, uriStr: String): Boolean = try {
        val u = Uri.parse(uriStr); val cr = activity.contentResolver
        val name = cr.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        if (name == null) false else { activity.saveAs(Saver.Job(id, name, cr.getType(u) ?: "video/mp4", null, u)); true }
    } catch (_: Exception) { false }

    /** Por qué se cerró la app las últimas veces (JSON); `since` = milisegundos de la última consulta. */
    @JavascriptInterface fun exitInfo(since: String): String = CrashInfo.take(activity, since.toLongOrNull() ?: 0L)
    @JavascriptInterface fun logAppend(line: String) = CrashInfo.logAppend(activity, line)
    @JavascriptInterface fun prevLog(): String = CrashInfo.prevLog(activity)
    @JavascriptInterface fun memInfo(): String = CrashInfo.mem(activity)

    // --- Motor de voz nativo (whisper.cpp) ---
    @JavascriptInterface fun wInfo(): String = WhisperNative.info(activity)
    @JavascriptInterface fun wPrepare(id: Int, model: String): String { WhisperNative.prepare(activity, id, model); return "ok" }
    @JavascriptInterface fun wDetect(id: Int, b64: String): String { WhisperNative.detect(activity, id, b64); return "ok" }
    @JavascriptInterface fun wAsr(id: Int, b64: String, lang: String, translate: Boolean, prompt: String, beam: Int): String {
        WhisperNative.asr(activity, id, b64, lang, translate, prompt.ifEmpty { null }, beam); return "ok" }
    @JavascriptInterface fun wCancel() = WhisperNative.cancel()
    @JavascriptInterface fun wDeleteModel(name: String): Int = WhisperNative.deleteModel(activity, name)
    @JavascriptInterface fun wDeleteModels(): Int = WhisperNative.deleteModels(activity)
    @JavascriptInterface fun lPrepare(id: Int): String { WhisperNative.llmPrepare(activity, id); return "ok" }
    @JavascriptInterface fun lPrepareModel(id: Int, name: String): String { WhisperNative.llmPrepare(activity, id, name); return "ok" }
    @JavascriptInterface fun lDeleteModel(name: String): Int = WhisperNative.llmDelete(activity, name)
    @JavascriptInterface fun lGenerate(id: Int, prompt: String, maxTokens: Int): String { WhisperNative.llmGenerate(activity, id, prompt, maxTokens); return "ok" }
    @JavascriptInterface fun lCancel() = WhisperNative.llmCancel()
    @JavascriptInterface fun lRelease() = WhisperNative.llmRelease()
    @JavascriptInterface fun lDelete(): Boolean = WhisperNative.llmDelete(activity) >= 0

    // --- Ver la película en VLC / MX Player con los subtítulos cargados ---
    @JavascriptInterface
    fun playWithSubs(srtUri: String): String {
        val video = activity.currentUri ?: return "Abre de nuevo el video desde Rótulo para poder reproducirlo"
        return try {
            val subs = Uri.parse(srtUri)
            val cr = activity.contentResolver
            // Ruta real del .srt (VLC la usa para cargar los subtítulos)
            var subPath = ""
            var subName = "subtitulos.srt"
            try {
                cr.query(subs, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        subName = c.getString(0) ?: subName
                        val rel = c.getString(1) ?: (Environment.DIRECTORY_DOWNLOADS + "/Rotulo/")
                        subPath = Environment.getExternalStorageDirectory().absolutePath + "/" + rel.trimEnd('/') + "/" + subName
                    }
                }
            } catch (_: Exception) {}
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(video, "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newUri(cr, "video", video).apply { addItem(ClipData.Item(subs)) }
                // MX Player
                putExtra("subs", arrayOf<android.os.Parcelable>(subs))
                putExtra("subs.enable", arrayOf<android.os.Parcelable>(subs))
                putExtra("subs.name", arrayOf(subName))
                putExtra("title", activity.currentName)
                // VLC
                if (subPath.isNotEmpty()) putExtra("subtitles_location", subPath)
            }
            val pm = activity.packageManager
            val players = pm.queryIntentActivities(i, 0)
            if (players.isEmpty()) return "No hay un reproductor de video instalado: instala VLC o MX Player desde Play Store"
            // Si está VLC o MX Player, se prefiere (son los que cargan subtítulos externos)
            val pref = listOf("org.videolan.vlc", "com.mxtech.videoplayer.pro", "com.mxtech.videoplayer.ad")
                .firstOrNull { pk -> players.any { it.activityInfo.packageName == pk } }
            activity.runOnUiThread {
                try {
                    if (pref != null) activity.startActivity(Intent(i).setPackage(pref))
                    else activity.startActivity(Intent.createChooser(i, "Ver con subtítulos"))
                } catch (e: Exception) {
                    try { activity.startActivity(Intent.createChooser(i, "Ver con subtítulos")) } catch (_: Exception) {}
                }
            }
            if (pref == null) "ok-other" else "ok"
        } catch (e: Exception) { "No se pudo abrir el reproductor: " + (e.message ?: "") }
    }

    // --- Audio nativo por partes ---
    /** true si el video abierto en la web es el mismo que la app puede leer de forma nativa. */
    @JavascriptInterface
    fun nativeAudioFor(name: String, size: Double): Boolean {
        if (activity.currentUri == null) return false
        val sameName = activity.currentName.isNotBlank() && activity.currentName == name
        val sameSize = activity.currentSize > 0 && activity.currentSize == size.toLong()
        return sameName || sameSize
    }

    // --- Trabajo en segundo plano ---
    @JavascriptInterface
    fun workStart(title: String) {
        activity.requestNotificationPermission()
        WorkService.acquirePage(activity.applicationContext, title)
    }

    @JavascriptInterface
    fun workUpdate(text: String, percent: Int) {
        try { WorkService.update(activity, text, percent) } catch (_: Exception) { }
    }

    @JavascriptInterface
    fun workEnd(text: String, ok: Boolean) {
        try { WorkService.finished(activity, text) } catch (_: Exception) { }
        WorkService.releasePage(activity.applicationContext)
    }

    // --- FFmpeg nativo ---
    @JavascriptInterface fun ffReady(): Boolean = NativeFfmpeg.ready(activity)
    @JavascriptInterface fun ffStart(argsJson: String): String = NativeFfmpeg.start(activity, activity.currentUri, argsJson)
    @JavascriptInterface fun ffStatus(id: String): String = NativeFfmpeg.status(id)
    @JavascriptInterface fun ffCancel(id: String) { NativeFfmpeg.cancel(id) }
    @JavascriptInterface fun remuxStart(): String = NativeFfmpeg.startRemux(activity, activity.currentUri)
    @JavascriptInterface
    fun ffCleanup() {
        try { NativeFfmpeg.outDir(activity).listFiles()?.forEach { it.delete() } } catch (_: Exception) { }
    }

    // --- Descargas (yt-dlp) ---
    @JavascriptInterface fun dlEngine(): String = Downloader.engine(activity).toString()
    @JavascriptInterface fun dlList(): String = Downloader.list()

    @JavascriptInterface
    fun dlStart(url: String, kind: String, quality: String): String {
        activity.requestNotificationPermission()
        return Downloader.start(activity, url.trim(), kind, quality)
    }

    @JavascriptInterface fun dlCancel(id: String) { Downloader.cancel(id) }

    @JavascriptInterface
    fun dlUpdate() {
        Downloader.updateNow(activity.applicationContext) { eng, msg ->
            activity.pushJs("__dlEvent", JSONObject().put("type", "engine").put("engine", eng).put("message", msg).toString())
        }
    }

    @JavascriptInterface fun openBrowser(url: String) { activity.openBrowser(url.ifBlank { "https://www.google.com" }) }

    @JavascriptInterface
    fun takeSharedLink(): String { val l = activity.sharedLink ?: ""; activity.sharedLink = null; return l }

    @JavascriptInterface
    fun preparePick(uriStr: String): Boolean = try { activity.pendingPick = Uri.parse(uriStr); true } catch (_: Exception) { false }

    @JavascriptInterface
    fun clipboardText(): String = try {
        val cm = activity.getSystemService(ClipboardManager::class.java)
        cm.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString() ?: ""
    } catch (_: Exception) { "" }

    /** true si Android puede restringir la app en segundo plano por ahorro de batería. */
    @JavascriptInterface
    fun batteryRestricted(): Boolean = try {
        !activity.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(activity.packageName)
    } catch (_: Exception) { false }

    @JavascriptInterface
    fun openBatterySettings() {
        activity.runOnUiThread {
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + activity.packageName))
                )
            } catch (_: Exception) {
                try { activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { }
            }
        }
    }

    // --- Video recibido desde "Compartir" ---
    @JavascriptInterface fun hasShared(): Boolean = activity.sharedUri != null
    @JavascriptInterface fun sharedName(): String = activity.sharedName
    @JavascriptInterface fun clearShared() { activity.sharedUri = null }

    private fun safeName(n: String): String =
        n.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "rotulo.mp4" }
}
