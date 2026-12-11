package co.rotulo.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lee la pista de audio de un video POR PARTES y la entrega como PCM de 16 kHz, mono, 16 bits,
 * que es lo que necesita Whisper. Nunca carga el archivo completo en memoria, así que sirve para
 * películas de varias horas.
 *
 * Remuestreo: promedio de las muestras de origen que caen en cada intervalo de salida
 * (filtro de caja + diezmado). Es suficiente para reconocimiento de voz.
 */
class PcmReader(private val context: Context, private val uri: Uri, startMs: Long, durMs: Long = 0L) : Closeable {

    companion object { const val OUT_RATE = 16000; private const val MASK33 = (1L shl 33) - 1 }

    private var extractor = MediaExtractor()
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()

    var srcRate: Int; private set
    var channels: Int; private set
    val mime: String
    val durationUs: Long
    val startSec: Double

    private var isFloat = false
    private var step: Double
    private var inputDone = false
    private var outputDone = false

    // ---- Tramos dañados en .ts: Android deja de leer antes del final (p. ej. «se cortó en 51:17») ----
    // Se busca en el archivo, por las marcas de tiempo de los paquetes, el punto donde sigue el audio y se
    // abre otro lector desde ese byte. El hueco (si lo hay) se rellena con silencio para no correr los tiempos.
    private val totalUs = durMs * 1000
    private var t0Us = 0L                  // primera marca del primer lector
    private var segBaseUs = 0L             // tiempo absoluto (desde el inicio de la película) del tramo actual
    private var segS0 = 0L                 // marca del lector en el comienzo del tramo
    private var lastAbsUs = 0L             // fin del último paquete enviado al decodificador
    private var expectOutUs = -1L
    private var pfd: ParcelFileDescriptor? = null
    private var fileSize = 0L
    private var headPts = -1L
    var resyncs = 0; private set
    private val notes = StringBuilder()
    fun takeNote(): String { val n = notes.toString(); notes.setLength(0); return n }
    private fun note(m: String) { if (notes.isNotEmpty()) notes.append(" | "); notes.append(m) }

    // Muestras mono de origen pendientes de convertir (posición fraccional en `pos`)
    private var src = FloatArray(1 shl 16)
    private var srcLen = 0
    private var pos = 0.0

    init {
        extractor.setDataSource(context, uri, null)
        var track = -1
        for (i in 0 until extractor.trackCount) {
            val m = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith("audio/")) { track = i; break }
        }
        if (track < 0) { extractor.release(); throw IllegalStateException("El video no tiene pista de audio") }
        extractor.selectTrack(track)
        val fmt = extractor.getTrackFormat(track)
        mime = fmt.getString(MediaFormat.KEY_MIME) ?: "audio/*"
        srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        step = srcRate.toDouble() / OUT_RATE

        // Algunos .ts no tienen índice ni duración y Android no sabe saltar dentro de ellos: el salto cae
        // al final (el audio "termina" en el acto) o en otro lugar. Se comprueba y, si falló, se avanza
        // desde el principio leyendo solo las marcas de tiempo (sin decodificar), que es rápido.
        val t0 = extractor.sampleTime.coerceAtLeast(0L)          // primera marca de tiempo del archivo
        t0Us = t0; segS0 = t0; segBaseUs = 0L
        var t = t0
        if (startMs > 0) {
            val target = t0 + startMs * 1000
            extractor.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            t = extractor.sampleTime
            if (t < 0 || t > target + 5_000_000 || t < target - 60_000_000) {
                extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                t = extractor.sampleTime
                while (t >= 0 && t < target - 200_000) { if (!extractor.advance()) { t = -1; break }; t = extractor.sampleTime }
            }
        }
        if (t < 0 && startMs > 0) {
            // Android no llega hasta ese punto (tramo dañado antes): se abre directamente desde el byte que toca
            if (resync(startMs * 1000)) t = extractor.sampleTime
        }
        startSec = if (t < 0) startMs / 1000.0 else (segBaseUs + (t - segS0)) / 1_000_000.0
        lastAbsUs = (startSec * 1e6).toLong()

        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(fmt, null, null, 0)
        codec.start()
    }

    /** Devuelve hasta `maxSamples` muestras de 16 kHz. Un arreglo vacío significa fin del audio. */
    fun read(maxSamples: Int): ShortArray {
        val out = ShortArray(maxSamples)
        var n = 0
        while (n < maxSamples) {
            // producir todo lo que alcance con lo ya decodificado
            while (n < maxSamples && pos + step <= srcLen) {
                val a = pos.toInt()
                val b = (pos + step).toInt().coerceAtMost(srcLen).coerceAtLeast(a + 1)
                var acc = 0f
                for (i in a until b) acc += src[i]
                val v = (acc / (b - a)) * 32767f
                out[n++] = v.coerceIn(-32768f, 32767f).toInt().toShort()
                pos += step
            }
            if (n >= maxSamples) break
            compact()
            if (outputDone) {
                // vaciar lo último que quedó
                if (srcLen > pos.toInt() && n < maxSamples) { pos = srcLen.toDouble() }
                break
            }
            pump()
        }
        return if (n == maxSamples) out else out.copyOf(n)
    }

    /** Un paso de decodificación: alimenta el decodificador y recoge una salida si está lista. */
    private fun pump() {
        if (!inputDone) {
            val ii = codec.dequeueInputBuffer(10_000)
            if (ii >= 0) {
                val buf = codec.getInputBuffer(ii)!!
                var size = extractor.readSampleData(buf, 0)
                if (size < 0 && totalUs > 0 && lastAbsUs < totalUs - 8_000_000 && resyncs < 60 && resync(nextTarget())) {
                    buf.clear(); size = extractor.readSampleData(buf, 0)
                }
                if (size < 0) {
                    codec.queueInputBuffer(ii, 0, 0, lastAbsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    val abs = segBaseUs + (extractor.sampleTime - segS0)
                    codec.queueInputBuffer(ii, 0, size, abs, 0)
                    lastAbsUs = abs + 1024L * 1_000_000 / srcRate.coerceAtLeast(1)
                    extractor.advance()
                }
            }
        }
        val oi = codec.dequeueOutputBuffer(info, 10_000)
        if (oi >= 0) {
            if (info.size > 0) {
                // hueco por un tramo saltado: silencio del mismo largo para que los tiempos sigan siendo reales
                val gap = if (expectOutUs >= 0) info.presentationTimeUs - expectOutUs else 0L
                if (gap in 80_000..900_000_000) {
                    val frames = (gap * srcRate / 1_000_000).toInt()
                    ensure(srcLen + frames); java.util.Arrays.fill(src, srcLen, srcLen + frames, 0f); srcLen += frames
                }
                val ob = codec.getOutputBuffer(oi)!!
                ob.position(info.offset); ob.limit(info.offset + info.size)
                val before = srcLen
                append(ob.slice().order(ByteOrder.nativeOrder()))
                expectOutUs = info.presentationTimeUs + (srcLen - before).toLong() * 1_000_000 / srcRate.coerceAtLeast(1)
            }
            codec.releaseOutputBuffer(oi, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
        } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val f = codec.outputFormat
            if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            step = srcRate.toDouble() / OUT_RATE
        }
    }

    /** Convierte la salida intercalada del decodificador a mono flotante y la agrega al búfer. */
    private fun append(bb: java.nio.ByteBuffer) {
        val ch = channels.coerceAtLeast(1)
        val frames = if (isFloat) bb.remaining() / 4 / ch else bb.remaining() / 2 / ch
        ensure(srcLen + frames)
        if (isFloat) {
            val fb = bb.asFloatBuffer()
            for (f in 0 until frames) { var s = 0f; for (c in 0 until ch) s += fb.get(); src[srcLen++] = s / ch }
        } else {
            val sb = bb.asShortBuffer()
            for (f in 0 until frames) { var s = 0f; for (c in 0 until ch) s += sb.get() / 32768f; src[srcLen++] = s / ch }
        }
    }

    // ---------------- búsqueda en el .ts ----------------

    private fun ensureFile(): Boolean {
        if (pfd != null) return true
        return try {
            pfd = context.contentResolver.openFileDescriptor(uri, "r"); fileSize = pfd!!.statSize
            if (fileSize <= 0) fileSize = FileInputStream(pfd!!.fileDescriptor).channel.size()
            fileSize > 1_000_000
        } catch (_: Exception) { false }
    }

    private fun readAt(off: Long, len: Int): ByteBuffer? = try {
        val ch = FileInputStream(pfd!!.fileDescriptor).channel
        val bb = ByteBuffer.allocate(len); var p = off
        while (bb.hasRemaining()) { val n = ch.read(bb, p); if (n <= 0) break; p += n }
        bb.flip(); bb
    } catch (_: Exception) { null }

    /** Primer PTS de audio (stream_id 0xC0–0xDF) desde `off`: (pts 90 kHz, byte del paquete) o null. */
    private fun audioPtsFrom(off: Long, window: Int = 1 shl 19): Pair<Long, Long>? {
        val b = readAt(off, window) ?: return null
        val n = b.limit()
        var i = 0
        while (i + 376 < n && !(b.get(i) == 0x47.toByte() && b.get(i + 188) == 0x47.toByte() && b.get(i + 376) == 0x47.toByte())) i++
        while (i + 188 <= n) {
            if (b.get(i) != 0x47.toByte()) { i++; continue }
            val pusi = (b.get(i + 1).toInt() and 0x40) != 0
            val afc = (b.get(i + 3).toInt() shr 4) and 3
            var p = i + 4
            if (afc == 2 || afc == 3) p += 1 + (b.get(i + 4).toInt() and 0xff)
            if (pusi && (afc == 1 || afc == 3) && p + 14 <= i + 188 &&
                b.get(p) == 0.toByte() && b.get(p + 1) == 0.toByte() && b.get(p + 2) == 1.toByte()) {
                val sid = b.get(p + 3).toInt() and 0xff
                val hasPts = (b.get(p + 7).toInt() and 0x80) != 0
                if (sid in 0xC0..0xDF && hasPts) {
                    val q = p + 9
                    val pts = ((b.get(q).toLong() and 0x0E) shl 29) or ((b.get(q + 1).toLong() and 0xFF) shl 22) or
                        ((b.get(q + 2).toLong() and 0xFE) shl 14) or ((b.get(q + 3).toLong() and 0xFF) shl 7) or
                        ((b.get(q + 4).toLong() and 0xFE) shr 1)
                    return Pair(pts, off + i)
                }
            }
            i += 188
        }
        return null
    }

    /** Tiempo absoluto (µs desde el comienzo de la película) del audio en `off`, y el byte exacto. */
    private fun absAt(off: Long): Pair<Long, Long>? {
        if (headPts < 0) headPts = audioPtsFrom(0)?.first ?: return null
        var o = off
        repeat(8) {
            val r = audioPtsFrom(o)
            if (r != null) return Pair(((r.first - headPts) and MASK33) * 100 / 9, r.second)
            o += 1 shl 19
            if (o >= fileSize) return null
        }
        return null
    }

    /** Busca el byte donde el audio va por `targetUs` y abre ahí un lector nuevo. */
    private fun resync(targetUs: Long): Boolean {
        if (!ensureFile()) return false
        val limitUs = if (totalUs > 0) totalUs + 600_000_000 else Long.MAX_VALUE   // marcas absurdas = tramo roto
        var lo = 0L; var hi = fileSize - 188
        var guard = 0
        while (hi - lo > (1 shl 18) && guard++ < 48) {
            val mid = (lo + hi) / 2
            val a = absAt(mid)
            if (a == null || a.first > limitUs || a.first >= targetUs) hi = mid else lo = mid
        }
        var off = lo
        for (attempt in 0 until 40) {
            if (off >= fileSize - 188) break
            val a = absAt(off)
            if (a == null) { off += 1 shl 20; continue }
            if (a.first in targetUs - 20_000_000..limitUs) {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(pfd!!.fileDescriptor, a.second, fileSize - a.second)
                    var tr = -1
                    for (k in 0 until ex.trackCount) if (ex.getTrackFormat(k).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { tr = k; break }
                    if (tr >= 0) {
                        ex.selectTrack(tr)
                        val s0 = ex.sampleTime
                        while (ex.sampleTime >= 0 && a.first + (ex.sampleTime - s0) < targetUs - 30_000) { if (!ex.advance()) break }
                        if (s0 >= 0 && ex.sampleTime >= 0) {
                            val skipped = (a.first + (ex.sampleTime - s0) - targetUs) / 1e6
                            try { extractor.release() } catch (_: Exception) { }
                            extractor = ex; segBaseUs = a.first; segS0 = s0; resyncs++
                            note("tramo con fallas en %s: se siguió leyendo desde ahí%s".format(clock(targetUs),
                                if (skipped > 1) " (se saltaron %.0f s)".format(skipped) else ""))
                            return true
                        }
                    }
                } catch (_: Exception) { }
                try { ex.release() } catch (_: Exception) { }
            }
            off = maxOf(off, a.second) + (1 shl 20)   // ese punto no sirve: se avanza ~1 MB (unos segundos)
        }
        note("no se pudo seguir leyendo el audio después de " + clock(targetUs))
        return false
    }

    // Si se vuelve a cortar casi en el mismo punto, se salta un poco más cada vez (2 s, 4 s, 6 s…)
    private var prevCut = -1L; private var sameCut = 0
    private fun nextTarget(): Long {
        val t = lastAbsUs + 50_000
        if (prevCut >= 0 && t - prevCut < 2_000_000) { sameCut++ } else sameCut = 0
        prevCut = t
        return t + sameCut * 2_000_000L
    }

    private fun clock(us: Long): String { val s = us / 1_000_000; return "%d:%02d".format(s / 60, s % 60) }

    private fun ensure(cap: Int) { if (cap > src.size) src = src.copyOf(maxOf(cap, src.size * 2)) }

    /** Descarta las muestras ya consumidas para que el búfer no crezca. */
    private fun compact() {
        val drop = pos.toInt()
        if (drop > 0) {
            System.arraycopy(src, drop, src, 0, srcLen - drop)
            srcLen -= drop; pos -= drop
        }
    }

    override fun close() {
        try { codec.stop() } catch (_: Exception) { }
        try { codec.release() } catch (_: Exception) { }
        try { extractor.release() } catch (_: Exception) { }
        try { pfd?.close() } catch (_: Exception) { }
    }
}
