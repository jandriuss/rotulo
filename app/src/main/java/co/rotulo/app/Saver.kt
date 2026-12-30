package co.rotulo.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Guarda en la carpeta que elige la persona: un texto (.srt) o un video que ya está en la Galería y se mueve. */
object Saver {
    /** Lo que está esperando a que se elija la carpeta. `src` vacío = es texto. */
    class Job(val id: String, val name: String, val mime: String, val text: String?, val src: Uri?)
    @Volatile var pending: Job? = null

    fun uriFor(c: Context, f: File): Uri = FileProvider.getUriForFile(c, c.packageName + ".archivos", f)

    /** «peli.mp4» → «peli (1).mp4» si ya existe. */
    fun free(dir: File, name: String): File {
        var f = File(dir, name); var i = 1
        val dot = name.lastIndexOf('.').let { if (it <= 0) name.length else it }
        while (f.exists()) f = File(dir, name.substring(0, dot) + " (${i++})" + name.substring(dot))
        return f
    }

    private fun reply(j: Job) = JSONObject().put("id", j.id)
    fun cancelled(j: Job) = reply(j).put("ok", false).put("cancelled", true)

    /** Carpeta elegida en el explorador de Rótulo (hay permiso para escribir directo). */
    fun toFolder(c: Context, j: Job, dest: File, progress: (Int) -> Unit): JSONObject = try {
        if (j.src == null) {
            val tmp = File(dest.path + ".tmp")
            tmp.writeText(j.text ?: "", Charsets.UTF_8)
            if (!tmp.renameTo(dest)) { tmp.delete(); throw IOException("no se pudo escribir en esa carpeta") }
        } else {
            val from = realPath(c, j.src)
            // En el mismo almacenamiento se mueve al instante. OJO: después de mover NO se borra el original por su URI,
            // porque la Galería ya la tiene apuntando al sitio nuevo y borraría el video recién movido.
            if (from == null || !from.renameTo(dest)) {
                val size = sizeOf(c, j.src)
                try { open(c, j.src).use { i -> dest.outputStream().use { o -> copy(i, o, size, progress) } } }
                catch (e: Exception) { dest.delete(); throw e }
                if (size > 0 && dest.length() != size) { dest.delete(); throw IOException("la copia quedó incompleta; el original sigue donde estaba") }
                c.contentResolver.delete(j.src, null, null)
            }
        }
        reply(j).put("ok", true).put("uri", uriFor(c, dest).toString()).put("where", nice(dest))
    } catch (e: Exception) { reply(j).put("ok", false).put("err", e.message ?: e.toString()) }

    /** Archivo creado con el selector de Android («Guardar como»). */
    fun toDocument(c: Context, j: Job, dest: Uri, progress: (Int) -> Unit): JSONObject = try {
        try {
            val out = c.contentResolver.openOutputStream(dest, "w") ?: throw IOException("no se pudo escribir en esa carpeta")
            var n = 0L; val size = j.src?.let { sizeOf(c, it) } ?: 0L
            out.use { o -> if (j.src == null) o.write((j.text ?: "").toByteArray(Charsets.UTF_8)) else open(c, j.src).use { i -> n = copy(i, o, size, progress) } }
            if (j.src != null && size > 0 && n != size) throw IOException("la copia quedó incompleta; el original sigue donde estaba")
        } catch (e: Exception) { try { DocumentsContract.deleteDocument(c.contentResolver, dest) } catch (_: Exception) { }; throw e }
        if (j.src != null) c.contentResolver.delete(j.src, null, null)
        reply(j).put("ok", true).put("uri", dest.toString()).put("where", "")
    } catch (e: Exception) { reply(j).put("ok", false).put("err", e.message ?: e.toString()) }

    private fun open(c: Context, u: Uri): InputStream = c.contentResolver.openInputStream(u) ?: throw IOException("no se encontró el video")
    private fun copy(i: InputStream, o: OutputStream, size: Long, progress: (Int) -> Unit): Long {
        val buf = ByteArray(1 shl 20); var n = 0L; var last = 0L
        while (true) {
            val r = i.read(buf); if (r < 0) break
            o.write(buf, 0, r); n += r
            val now = System.currentTimeMillis()
            if (size > 0 && now - last > 700) { last = now; progress((n * 100 / size).toInt().coerceAtMost(100)) }
        }
        o.flush(); return n
    }
    private fun sizeOf(c: Context, u: Uri): Long = try { c.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: -1L } catch (_: Exception) { -1L }
    @Suppress("DEPRECATION")
    private fun realPath(c: Context, u: Uri): File? = try {
        c.contentResolver.query(u, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }?.let { File(it) }?.takeIf { it.isFile }
    } catch (_: Exception) { null }
    private fun nice(f: File) = f.path.replace(Regex("^/storage/emulated/\\d+/"), "").replace(Regex("^/storage/"), "Memoria ").substringBeforeLast('/')
}
