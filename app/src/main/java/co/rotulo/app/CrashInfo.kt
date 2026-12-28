package co.rotulo.app

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Por qué se cerró Rótulo: errores de Java (se guardan al ocurrir), reinicios de la página y el motivo
 * que Android registra al cerrar el proceso (memoria, error nativo, etc.). La página lo muestra en
 * «Detalles técnicos» al volver a abrir la app.
 */
object CrashInfo {
    private fun notes(c: Context) = File(c.filesDir, "notas_cierre.txt")

    fun note(c: Context, msg: String) {
        try { notes(c).appendText("${System.currentTimeMillis()}\t$msg\n") } catch (_: Exception) { }
    }

    // ---- Registro técnico que sobrevive al cierre: la sesión anterior queda en registro_anterior.txt ----
    private fun logNow(c: Context) = File(c.filesDir, "registro_actual.txt")
    private fun logPrev(c: Context) = File(c.filesDir, "registro_anterior.txt")
    private val logLock = Any()

    /** Al arrancar el proceso: lo de la sesión anterior pasa a «anterior». */
    fun rotateLog(c: Context) = synchronized(logLock) {
        try { val n = logNow(c); if (n.exists() && n.length() > 0) { logPrev(c).delete(); n.renameTo(logPrev(c)) } } catch (_: Exception) { }
    }

    fun logAppend(c: Context, line: String) = synchronized(logLock) {
        try {
            val f = logNow(c)
            if (f.length() > 1_500_000) { val keep = f.readText().takeLast(700_000); f.writeText(keep.substringAfter('\n')) }
            f.appendText(line + "\n")
        } catch (_: Exception) { }
    }

    fun prevLog(c: Context): String = synchronized(logLock) {
        try { val f = logPrev(c); if (!f.exists()) "" else f.readText().lines().takeLast(400).joinToString("\n") } catch (_: Exception) { "" }
    }

    /** Memoria del celular y de la app, en MB. */
    fun mem(c: Context): String {
        return try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
            val pss = try { am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))[0].totalPss / 1024 } catch (_: Exception) { -1 }
            JSONObject().put("libre", mi.availMem / 1048576).put("total", mi.totalMem / 1048576)
                .put("umbral", mi.threshold / 1048576).put("baja", mi.lowMemory).put("app", pss).toString()
        } catch (e: Exception) { "{}" }
    }

    fun install(app: Context) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            note(app, "error en ${t.name}: " + Log.getStackTraceString(e).lines().take(8).joinToString(" | "))
            prev?.uncaughtException(t, e)
        }
    }

    /** Devuelve (y borra) las notas guardadas más las salidas del proceso que Android registró desde `since`. */
    fun take(c: Context, since: Long): String {
        val arr = JSONArray()
        try {
            val f = notes(c)
            if (f.exists()) {
                f.readLines().forEach { l -> val p = l.split('\t', limit = 2); if (p.size == 2) arr.put(JSONObject().put("t", p[0].toLong()).put("msg", p[1])) }
                f.delete()
            }
        } catch (_: Exception) { }
        if (Build.VERSION.SDK_INT >= 30) try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            for (x in am.getHistoricalProcessExitReasons(c.packageName, 0, 5)) {
                if (x.timestamp <= since) continue
                if (x.processName != null && x.processName != c.packageName) continue   // procesos auxiliares (la página): no son la app
                val why = when (x.reason) {
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "Android la cerró por falta de memoria"
                    ApplicationExitInfo.REASON_CRASH -> "error de la app (Java)"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "error en un motor nativo (voz o modelo de lenguaje)"
                    ApplicationExitInfo.REASON_ANR -> "la app dejó de responder"
                    ApplicationExitInfo.REASON_USER_REQUESTED ->
                        if (x.description?.contains("remove task", true) == true) "la quitaste de las apps recientes (deslizar o «Cerrar todo»)"
                        else "la cerraste tú (o se forzó la detención)"
                    ApplicationExitInfo.REASON_USER_STOPPED -> "detenida desde Ajustes"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Android la cerró por usar demasiados recursos"
                    ApplicationExitInfo.REASON_SIGNALED -> "Android la detuvo (señal ${x.status})"
                    ApplicationExitInfo.REASON_EXIT_SELF -> "se cerró normalmente"
                    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "cambio de permisos"
                    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "falló un componente del que depende"
                    else -> "motivo ${x.reason}"
                }
                val mb = x.pss / 1024
                arr.put(JSONObject().put("t", x.timestamp).put("msg", "la app se cerró: $why${if (mb > 0) " · memoria usada ${mb} MB" else ""}${x.description?.let { " · $it" } ?: ""}"))
            }
        } catch (_: Exception) { }
        return arr.toString()
    }
}
