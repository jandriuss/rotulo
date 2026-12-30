package co.rotulo.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Explorador de carpetas de Rótulo. El selector de Android no siempre muestra las carpetas ocultas (las que empiezan
 * con punto o tienen .nomedia); este sí. Necesita el permiso «Acceso a todos los archivos», que solo se pide aquí,
 * cuando la persona entra, y se puede quitar en Ajustes.
 *
 * Modos: «open» elige un video (o .srt) y devuelve EXTRA_PATH; «dir» elige una carpeta para guardar.
 * No puede ver lo que Android aísla: Carpeta segura, Espacio privado, bóvedas de otras apps ni Android/data.
 */
class FolderActivity : ComponentActivity() {

    companion object {
        const val EXTRA_MODE = "modo"
        const val EXTRA_START = "inicio"
        const val EXTRA_NAME = "nombre"
        const val EXTRA_PATH = "ruta"
        private const val PREF = "rotulo"
        val SUBS = setOf("srt", "vtt", "ass", "ssa", "sub")
        private val VIDEO = setOf("mp4", "m4v", "mov", "mkv", "webm", "avi", "wmv", "asf", "flv", "f4v", "mpg", "mpeg", "mpe", "vob",
            "ts", "m2ts", "mts", "m2t", "tp", "3gp", "3g2", "ogv", "ogg", "divx", "xvid", "rm", "rmvb", "dv", "mxf", "nut", "y4m", "amv",
            "mjpeg", "qt", "hevc", "h264", "h265", "264", "265")

        fun canUse() = Build.VERSION.SDK_INT >= 30
        fun allowed() = canUse() && Environment.isExternalStorageManager()

        /** Orden y filtro de una carpeta: primero las carpetas ocultas (es lo que se viene a buscar), luego las demás y los videos. */
        fun entries(dir: File, withFiles: Boolean): List<File>? {
            val all = dir.listFiles() ?: return null
            return all.filter { it.isDirectory || (withFiles && it.extension.lowercase(Locale.ROOT).let { e -> e in VIDEO || e in SUBS }) }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { !it.name.startsWith(".") }.thenBy { it.name.lowercase(Locale.ROOT) })
        }

        fun size(n: Long) = when {
            n >= 1L shl 30 -> String.format(Locale("es"), "%.1f GB", n / (1L shl 30).toDouble())
            n >= 1L shl 20 -> "${n shr 20} MB"
            else -> "${(n shr 10).coerceAtLeast(1)} KB"
        }
    }

    private class Row(val file: File, val title: String, val sub: String, val dir: Boolean, val dim: Boolean)

    private val saving get() = intent.getStringExtra(EXTRA_MODE) == "dir"
    private var here: File? = null             // null = lista de almacenamientos
    private var rows: List<Row> = emptyList()
    private var asked = false
    private lateinit var path: TextView
    private lateinit var empty: TextView
    private lateinit var list: ListView
    private lateinit var bar: LinearLayout
    private lateinit var saveBtn: Button

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val prefs get() = getSharedPreferences(PREF, Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!canUse()) { finish(); return }
        onBackPressedDispatcher.addCallback(this) { up() }
        asked = savedInstanceState?.getBoolean("asked") ?: false
        here = savedInstanceState?.getString("here")?.let { File(it) }
        if (allowed()) build() else explain()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean("asked", asked); here?.let { out.putString("here", it.path) }
    }

    override fun onResume() {
        super.onResume()
        if (asked && allowed() && !this::list.isInitialized) build()       // vuelve de Ajustes con el permiso dado
    }

    private fun text(t: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }
    private val muted = 0xFF9A9DA6.toInt()
    private fun small(t: String, f: () -> Unit) = Button(this).apply {      // que los tres quepan en una línea en pantallas angostas
        text = t; isAllCaps = false; textSize = 14f; maxLines = 1; minWidth = 0; minimumWidth = 0; setPadding(dp(12), 0, dp(12), 0); setOnClickListener { f() }
    }

    /** Antes de mandar a la persona a Ajustes se le dice para qué es el permiso y qué alcanza. */
    private fun explain() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(28), dp(22), dp(22)) }
        box.addView(text("Ver todas las carpetas", 22f, bold = true))
        box.addView(text("Para mostrar carpetas ocultas, Android exige el permiso «Acceso a todos los archivos».\n\n" +
            "Rótulo lo usa solo aquí, para que elijas un video o la carpeta donde guardar. No sube ni borra tus archivos, y puedes quitar el permiso cuando quieras en Ajustes.\n\n" +
            "En la pantalla que sigue, activa el interruptor de Rótulo y vuelve atrás.", 16f, muted).apply { setPadding(0, dp(14), 0, dp(20)) })
        box.addView(Button(this).apply { text = "Dar permiso"; isAllCaps = false; setOnClickListener { asked = true; openSettings() } })
        box.addView(Button(this).apply { text = "Cancelar"; isAllCaps = false; setOnClickListener { cancel() } })
        setContentView(box)
    }

    private fun openSettings() {
        try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
        catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            catch (_: Exception) { Toast.makeText(this, "Este celular no ofrece ese permiso", Toast.LENGTH_LONG).show() }
        }
    }

    private fun build() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(10)) }
        head.addView(text(if (saving) "Elige dónde guardar" else "Elige un video", 20f, bold = true))
        path = text("", 14f, muted).apply { setPadding(0, dp(4), 0, 0); maxLines = 2; ellipsize = TextUtils.TruncateAt.START }
        head.addView(path)
        root.addView(head)
        empty = text("", 15f, muted).apply { setPadding(dp(16), dp(24), dp(16), dp(24)); visibility = View.GONE }
        root.addView(empty)
        list = ListView(this).apply {
            adapter = rowsAdapter
            setOnItemClickListener { _, _, i, _ -> rows.getOrNull(i)?.let { tap(it) } }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        bar = LinearLayout(this).apply { gravity = Gravity.END; setPadding(dp(10), dp(6), dp(10), dp(8)) }
        bar.addView(small("Cancelar") { cancel() })
        if (saving) {
            bar.addView(small("Nueva carpeta") { newFolder() })
            saveBtn = small("Guardar aquí") { here?.let { done(it) } }
            bar.addView(saveBtn)
        }
        root.addView(bar)
        setContentView(root)
        val first = here ?: listOf(intent.getStringExtra(EXTRA_START), prefs.getString("carpeta", null))
            .firstOrNull { !it.isNullOrBlank() && File(it).isDirectory }?.let { File(it) }
        go(first ?: Environment.getExternalStorageDirectory())
    }

    private fun volumes(): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        if (Build.VERSION.SDK_INT >= 30) for (v in getSystemService(StorageManager::class.java).storageVolumes) {
            val d = v.directory ?: continue
            out += d to (if (v.isPrimary) "Almacenamiento del celular" else v.getDescription(this) ?: d.name)
        }
        return out.ifEmpty { listOf(Environment.getExternalStorageDirectory() to "Almacenamiento del celular") }
    }

    private fun label(d: File): String {
        for ((r, n) in volumes()) if (d.path == r.path || d.path.startsWith(r.path + "/")) return n + d.path.removePrefix(r.path).replace("/", "  ›  ")
        return d.path
    }

    private fun go(d: File?) {
        here = d
        path.text = if (d == null) "Almacenamientos" else label(d)
        if (saving) saveBtn.isEnabled = d != null && d.canWrite()
        Thread {
            val r: List<Row>? = if (d == null) volumes().map { (f, n) -> Row(f, n, size(f.usableSpace) + " libres", true, false) }
            else entries(d, !saving)?.map { f ->
                if (f.isDirectory) {
                    val h = f.name.startsWith("."); val g = !h && File(f, ".nomedia").exists()
                    Row(f, f.name, if (h) "Carpeta oculta" else if (g) "Carpeta que no sale en la Galería" else "Carpeta", true, h || g)
                } else Row(f, f.name, size(f.length()) + " · " + DateFormat.getDateInstance(DateFormat.MEDIUM, Locale("es")).format(Date(f.lastModified())), false, false)
            }
            runOnUiThread {
                if (isDestroyed || here != d) return@runOnUiThread
                rows = r ?: emptyList(); rowsAdapter.notifyDataSetChanged(); list.setSelection(0)
                empty.text = if (r == null) "Android no deja ver esta carpeta." else if (saving) "No hay carpetas aquí. Puedes guardar en esta." else "No hay videos ni carpetas aquí."
                empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        }.start()
    }

    private val rowsAdapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val v = old as? LinearLayout ?: LinearLayout(this@FolderActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(11), dp(16), dp(11))
                addView(text("", 16f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.MIDDLE }); addView(text("", 13f, muted))
            }
            val r = rows[i]
            (v.getChildAt(0) as TextView).apply { text = (if (r.dir) "📁  " else "🎬  ") + r.title; setTextColor(if (r.dim) 0xFFFFD27A.toInt() else Color.WHITE) }
            (v.getChildAt(1) as TextView).text = r.sub
            return v
        }
    }

    private fun tap(r: Row) { if (r.dir) go(r.file) else done(r.file) }

    private fun up() {
        val d = here
        if (!this::list.isInitialized || d == null) { cancel(); return }
        val vol = volumes()
        if (vol.any { it.first.path == d.path }) { if (vol.size > 1) go(null) else cancel() } else go(d.parentFile)
    }

    private fun newFolder() {
        val d = here ?: return
        val name = EditText(this).apply { hint = "Nombre"; inputType = InputType.TYPE_CLASS_TEXT; setSingleLine() }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0); addView(name)
            addView(text("Si el nombre empieza con un punto (por ejemplo .Privado), la carpeta queda oculta.", 13f, muted)) }
        AlertDialog.Builder(this).setTitle("Nueva carpeta").setView(box).setNegativeButton("Cancelar", null)
            .setPositiveButton("Crear") { _, _ ->
                val n = name.text.toString().trim().replace(Regex("[\\\\/:*?\"<>|\\n]"), "_")
                val f = File(d, n)
                if (n.isEmpty() || n == "." || n == "..") Toast.makeText(this, "Escribe un nombre", Toast.LENGTH_SHORT).show()
                else if (f.isDirectory || f.mkdirs()) go(f)
                else Toast.makeText(this, "No se pudo crear la carpeta aquí", Toast.LENGTH_LONG).show()
            }.show()
    }

    private fun done(f: File) {
        prefs.edit().putString("carpeta", (if (f.isDirectory) f else f.parentFile ?: f).path).apply()
        setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_PATH, f.path)); finish()
    }
    private fun cancel() { setResult(Activity.RESULT_CANCELED); finish() }
}
