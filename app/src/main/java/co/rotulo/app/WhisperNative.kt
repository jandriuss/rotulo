package co.rotulo.app

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Motor de voz nativo (whisper.cpp). Corre directamente en el procesador con varios núcleos,
 * en lugar del motor de IA del WebView (que en Android solo puede usar 1 núcleo).
 * Todas las operaciones van en un único hilo: el contexto de whisper no admite llamadas simultáneas.
 */
object WhisperNative {
    @JvmStatic external fun nInit(path: String): Long
    @JvmStatic external fun nFree(ctx: Long)
    @JvmStatic external fun nCancel()
    @JvmStatic external fun nSystemInfo(): String
    @JvmStatic external fun nLangStr(id: Int): String
    @JvmStatic external fun nDetect(ctx: Long, pcm: ShortArray, threads: Int): FloatArray?
    @JvmStatic external fun nTranscribe(ctx: Long, pcm: ShortArray, lang: String, translate: Boolean,
                                        prompt: String?, threads: Int, beam: Int, vad: Boolean): ByteArray
    @JvmStatic external fun nVadInit(path: String): Boolean

    // Modelos oficiales de whisper.cpp (cuantizados a 8 bits: casi la misma calidad, la mitad de tamaño)
    private const val HF = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/"
    val MODELS = mapOf("base" to "ggml-base-q8_0.bin", "small" to "ggml-small-q8_0.bin",
        "turbo" to "ggml-large-v3-turbo-q8_0.bin")   // «Máxima»: transcribe mucho mejor (sobre todo con ruido), no traduce

    var libName = ""
    var loadError: String? = null
    val available: Boolean by lazy {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: ""
        val cpu = try { File("/proc/cpuinfo").readText() } catch (_: Exception) { "" }
        // La librería de 64 bits usa instrucciones ARMv8.2 (dotprod, fp16): sin ellas el procesador se cerraría
        if (abi == "arm64-v8a" && !(cpu.contains("asimddp") && cpu.contains("fphp"))) {
            loadError = "el procesador no tiene las instrucciones necesarias (ARMv8.2)"; return@lazy false
        }
        try { System.loadLibrary("rotulo_whisper"); libName = "rotulo_whisper ($abi)"; true }
        catch (e: Throwable) { loadError = e.message; false }
    }

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "rotulo-whisper").apply { priority = Thread.NORM_PRIORITY + 1 } }
    private val gen = AtomicInteger(0)   // al cancelar, las tareas en cola se descartan
    @Volatile private var ctx = 0L
    @Volatile private var ctxModel = ""
    private var vadReady = false
    /** En «Máxima» nada más trabaja al mismo tiempo que la voz: se usan todos los núcleos rápidos. */
    private val useThreads: Int get() = if (ctxModel == "turbo") fastCores else threads

    /** Núcleos rápidos (en procesadores big.LITTLE usar los lentos empeora el tiempo). */
    val fastCores: Int by lazy {
        val n = Runtime.getRuntime().availableProcessors()
        val freqs = (0 until n).mapNotNull { i ->
            try { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() } catch (_: Exception) { null }
        }
        val big = if (freqs.size == n && freqs.isNotEmpty()) freqs.count { it > freqs.minOrNull()!! } else 0
        (if (big in 2..8) big else minOf(4, n)).coerceIn(1, 8)
    }
    val threads: Int by lazy {
        val n = Runtime.getRuntime().availableProcessors()
        val freqs = (0 until n).mapNotNull { i ->
            try { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() } catch (_: Exception) { null }
        }
        val big = if (freqs.size == n && freqs.isNotEmpty()) freqs.count { it > freqs.minOrNull()!! } else 0
        // Se deja un núcleo rápido libre: ahí corre la traducción al español al mismo tiempo. Si la voz compartiera ese
        // núcleo, todos sus hilos esperarían al más lento (en el registro: 37-67 s en vez de 6 s por parte).
        val fast = if (big in 2..8) big else minOf(4, n)
        (if (fast >= 3) fast - 1 else fast).coerceIn(1, 8)
    }

    fun modelFile(c: Context, name: String) = File(File(c.filesDir, "whisper").apply { mkdirs() }, MODELS[name] ?: name)

    fun info(c: Context): String = JSONObject().apply {
        put("available", available); put("lib", libName); put("error", loadError ?: JSONObject.NULL)
        put("threads", threads); put("cores", Runtime.getRuntime().availableProcessors())
        put("sys", if (available) try { nSystemInfo() } catch (_: Throwable) { "" } else "")
        val m = JSONObject(); MODELS.keys.forEach { k -> val f = modelFile(c, k); m.put(k, if (f.exists()) f.length() else 0) }
        put("models", m); put("loaded", ctxModel)
        val lf = llmFile(c); put("llm", if (lf.exists()) lf.length() else 0); val hf = llmFile(c, "hy"); put("hy", if (hf.exists()) hf.length() else 0); put("llmLoaded", llm != 0L); put("fast", fastCores)
    }.toString()

    fun cancel() { gen.incrementAndGet(); if (available) try { nCancel() } catch (_: Throwable) {} }

    private fun run(c: MainActivity, id: Int, block: () -> JSONObject) {
        val g = gen.get()
        exec.execute {
            if (g != gen.get()) { c.pushJs("__wEvt", JSONObject().put("type", "error").put("id", id).put("msg", "cancelado").toString()); return@execute }
            val out = try { block() } catch (e: Throwable) { JSONObject().put("type", "error").put("msg", e.message ?: e.toString()) }
            out.put("id", id)
            c.pushJs("__wEvt", out.toString())
        }
    }

    /** Descarga (si falta) y carga el modelo. Avisa el avance con eventos «dl». */
    fun prepare(c: MainActivity, id: Int, name: String) = run(c, id) {
        if (!available) throw IllegalStateException("motor nativo no disponible: $loadError")
        val f = modelFile(c, name)
        if (!f.exists()) download(c, name, f)
        if (llm != 0L) { LlmNative.nFree(llm); llm = 0L }     // nunca los dos modelos a la vez: ~2 GB menos de memoria
        if (ctxModel != name || ctx == 0L) {
            if (ctx != 0L) { nFree(ctx); ctx = 0L; ctxModel = "" }
            val t = System.currentTimeMillis()
            ctx = nInit(f.absolutePath)
            if (ctx == 0L) { f.delete(); throw IOException("el modelo descargado no se pudo abrir (se borró; vuelve a intentar)") }
            ctxModel = name
            c.pushJs("__wEvt", JSONObject().put("type", "log").put("msg", "voz nativa: modelo $name cargado en ${System.currentTimeMillis() - t} ms · $useThreads hilos · $libName").toString())
        }
        if (name == "turbo" && !vadReady) vadReady = try {
            val v = File(c.filesDir, "silero-vad.bin")
            if (v.length() == 0L) c.assets.open("silero-vad.bin").use { i -> v.outputStream().use { o -> i.copyTo(o) } }
            nVadInit(v.absolutePath)
        } catch (_: Exception) { false }
        JSONObject().put("type", "ready").put("model", name).put("vad", vadReady)
    }

    private fun download(c: MainActivity, name: String, dest: File, url: String = HF + (MODELS[name] ?: name)) {
        val part = File(dest.path + ".part")
        var lastErr: Exception? = null
        for (attempt in 1..6) {
            try {
                var have = if (part.exists()) part.length() else 0L
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true; connectTimeout = 20000; readTimeout = 30000
                    if (have > 0) setRequestProperty("Range", "bytes=$have-")
                }
                val code = conn.responseCode
                if (code == 416) { part.delete(); throw IOException("el archivo a medias no servía; se descarga de nuevo") }
                if (code == 200) have = 0L else if (code != 206) throw IOException("HTTP $code")
                val total = have + conn.contentLengthLong.coerceAtLeast(0)
                conn.inputStream.use { inp ->
                    FileOutputStream(part, have > 0).use { out ->
                        val buf = ByteArray(1 shl 16); var last = 0L; var done = have
                        while (true) {
                            val n = inp.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            val now = System.currentTimeMillis()
                            if (now - last > 700) { last = now
                                c.pushJs("__wEvt", JSONObject().put("type", "dl").put("model", name).put("loaded", done).put("total", total).toString()) }
                        }
                    }
                }
                if (total > 0 && part.length() < total) throw IOException("descarga incompleta")
                if (!part.renameTo(dest)) throw IOException("no se pudo guardar el modelo")
                c.pushJs("__wEvt", JSONObject().put("type", "dl").put("model", name).put("loaded", dest.length()).put("total", dest.length()).toString())
                return
            } catch (e: Exception) {
                lastErr = e
                c.pushJs("__wEvt", JSONObject().put("type", "log").put("msg", "la descarga del modelo se cortó (${e.message}); reintento $attempt de 6").toString())
                Thread.sleep(3000L * attempt)
            }
        }
        throw IOException("no se pudo descargar el modelo${if (name == "llm") " de lenguaje" else if (name == "hy") " traductor" else " de voz"}: ${lastErr?.message}")
    }

    private fun pcm(b64: String): ShortArray {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return ShortArray(sb.remaining()).also { sb.get(it) }
    }

    fun detect(c: MainActivity, id: Int, b64: String) = run(c, id) {
        if (ctx == 0L) throw IllegalStateException("modelo no cargado")
        val probs = nDetect(ctx, pcm(b64), useThreads) ?: throw IOException("no se pudo detectar el idioma")
        val top = probs.withIndex().sortedByDescending { it.value }.take(5)
        val arr = JSONArray(); top.forEach { arr.put(JSONArray().put(nLangStr(it.index)).put(it.value.toDouble())) }
        JSONObject().put("type", "detect").put("top", arr)
    }

    fun asr(c: MainActivity, id: Int, b64: String, lang: String, translate: Boolean, prompt: String?, beam: Int) = run(c, id) {
        if (ctx == 0L) throw IllegalStateException("modelo no cargado")
        val t = System.currentTimeMillis()
        val raw = String(nTranscribe(ctx, pcm(b64), lang, translate, prompt, useThreads, beam, ctxModel == "turbo" && vadReady), Charsets.UTF_8)
        JSONObject().put("type", "asr").put("res", JSONObject(raw)).put("ms", System.currentTimeMillis() - t)
    }

    // --- Modelos de texto (llama.cpp). «qwen»: general, mejora y traduce con contexto. «hy»: hecho solo para traducir ---
    private val LLMS = mapOf(
        "qwen" to "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
        "hy" to "https://huggingface.co/tencent/Hy-MT2-1.8B-GGUF/resolve/main/Hy-MT2-1.8B-Q4_K_M.gguf")
    @Volatile private var llm = 0L
    @Volatile private var llmName = ""
    fun llmFile(c: Context, name: String = "qwen") =
        File(File(c.filesDir, "llm").apply { mkdirs() }, (LLMS[name] ?: LLMS.getValue("qwen")).substringAfterLast('/'))

    fun llmPrepare(c: MainActivity, id: Int, name: String = "qwen") = run(c, id) {
        if (!available) throw IllegalStateException("motor nativo no disponible: $loadError")
        val url = LLMS[name] ?: throw IllegalArgumentException("modelo desconocido: $name")
        val f = llmFile(c, name)
        if (!f.exists()) download(c, if (name == "qwen") "llm" else name, f, url)
        if (ctx != 0L) { nFree(ctx); ctx = 0L; ctxModel = "" }  // el modelo de voz no se usa durante la mejora
        if (llm != 0L && llmName != name) { LlmNative.nFree(llm); llm = 0L }
        if (llm == 0L) {
            val t = System.currentTimeMillis()
            llm = LlmNative.nInit(f.absolutePath, 4096, fastCores)
            if (llm == 0L) { f.delete(); throw IOException("el modelo de lenguaje no se pudo abrir (se borró; vuelve a intentar)") }
            llmName = name
            c.pushJs("__wEvt", JSONObject().put("type", "log").put("msg", "modelo de texto «$name» cargado en ${System.currentTimeMillis() - t} ms · $fastCores hilos").toString())
        }
        JSONObject().put("type", "ready").put("model", "llm")
    }

    fun llmGenerate(c: MainActivity, id: Int, prompt: String, maxTokens: Int) = run(c, id) {
        if (llm == 0L) throw IllegalStateException("modelo de lenguaje no cargado")
        val t = System.currentTimeMillis()
        val out = String(LlmNative.nGenerate(llm, prompt.toByteArray(Charsets.UTF_8), maxTokens, 0f), Charsets.UTF_8)
        if (out.startsWith("ERR:")) throw IOException("modelo de lenguaje: " + out.substring(4))
        JSONObject().put("type", "llm").put("text", out).put("ms", System.currentTimeMillis() - t)
    }

    fun llmCancel() { gen.incrementAndGet(); if (available) try { LlmNative.nCancel() } catch (_: Throwable) {} }
    fun llmRelease() { exec.execute { if (llm != 0L) { LlmNative.nFree(llm); llm = 0L } } }
    fun llmDelete(c: Context, name: String = "qwen"): Int {
        val f = llmFile(c, name); val part = File(f.path + ".part"); val mb = ((f.length() + part.length()) / 1048576).toInt()
        llmCancel(); llmRelease(); exec.execute { f.delete(); part.delete() }
        return mb
    }

    /** Borra un solo modelo de voz (y su descarga a medias). Devuelve los MB liberados. */
    fun deleteModel(c: Context, name: String): Int {
        val f = modelFile(c, name); val part = File(f.path + ".part")
        val mb = ((f.length() + part.length()) / 1048576).toInt()
        exec.execute { if (ctxModel == name && ctx != 0L) { nFree(ctx); ctx = 0L; ctxModel = "" }; f.delete(); part.delete() }
        return mb
    }

    fun deleteModels(c: Context): Int {
        cancel()
        exec.execute { if (ctx != 0L) { nFree(ctx); ctx = 0L; ctxModel = "" } }
        var n = 0; File(c.filesDir, "whisper").listFiles()?.forEach { if (it.delete()) n++ }
        return n
    }
}
