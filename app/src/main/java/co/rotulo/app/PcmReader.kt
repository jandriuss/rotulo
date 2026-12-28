package co.rotulo.app

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lee la pista de audio de un video POR PARTES y la entrega como PCM de 16 kHz, mono, 16 bits,
 * que es lo que necesita Whisper. Nunca carga el archivo completo en memoria, así que sirve para
 * películas de varias horas.
 *
 * De dónde sale el audio comprimido:
 *  - .ts con audio AAC → [TsAudio], lector propio que no se detiene en los tramos dañados;
 *  - todo lo demás (mp4, mkv, webm…) → el lector de Android (MediaExtractor).
 *
 * La salida es una línea de tiempo continua: la muestra número n corresponde SIEMPRE al segundo
 * startSec + n/16000 de la película. Los huecos (tramos dañados o sin audio) salen como silencio.
 *
 * Remuestreo: promedio de las muestras de origen que caen en cada intervalo de salida
 * (filtro de caja + diezmado). Es suficiente para reconocimiento de voz.
 */
class PcmReader(
    private val context: Context, private val uri: Uri, startMs: Long, durMs: Long = 0L,
    private val openFd: () -> ParcelFileDescriptor?
) : Closeable {

    companion object { const val OUT_RATE = 16000 }

    /** Entrega trozos de audio comprimido con su hora (µs desde el comienzo de la película). */
    private interface Source : Closeable {
        val label: String
        val mime: String
        val durationUs: Long
        fun format(): MediaFormat
        fun seek(us: Long)
        /** Copia el trozo actual y avanza. -1 = fin; -2 = cambió el formato: hay que volver a crear el decodificador. */
        fun next(buf: ByteBuffer): Int
        val timeUs: Long
        /** true si el «fin» es el final físico del archivo (no que el lector se haya rendido). */
        val realEnd: Boolean
        fun note(): String = ""
    }

    private inner class ExtractorSource : Source {
        override val label = "lector de Android"
        private val ex = MediaExtractor()
        private val fmt: MediaFormat
        private val t0: Long
        private var fd: ParcelFileDescriptor? = null
        override val mime: String
        override val durationUs: Long
        override var timeUs = 0L; private set
        override val realEnd = false

        init {
            try {
                try { ex.setDataSource(context, uri, null) }
                catch (e: Exception) { fd = openFd() ?: throw e; ex.setDataSource(fd!!.fileDescriptor) }
                var track = -1
                for (i in 0 until ex.trackCount) {
                    val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (m.startsWith("audio/")) { track = i; break }
                }
                if (track < 0) throw IllegalStateException("El video no tiene pista de audio")
                ex.selectTrack(track)
                fmt = ex.getTrackFormat(track)
                mime = fmt.getString(MediaFormat.KEY_MIME) ?: "audio/*"
                durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
                t0 = if (durationUs > 0) 0L else ex.sampleTime.coerceAtLeast(0L)
            } catch (e: Exception) { close(); throw e }
        }

        override fun format() = fmt

        override fun seek(us: Long) {
            if (us <= 0) { ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); return }
            // Algunos archivos no tienen índice y el salto cae en otro lugar: se comprueba y, si falló, se avanza
            // desde el principio leyendo solo las marcas de tiempo (sin decodificar), que es rápido.
            val target = t0 + us
            ex.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val t = ex.sampleTime
            if (t < 0 || t > target + 5_000_000 || t < target - 60_000_000) {
                ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                while (ex.sampleTime in 0 until target - 200_000) if (!ex.advance()) break
            }
        }

        override fun next(buf: ByteBuffer): Int {
            val n = ex.readSampleData(buf, 0)
            if (n < 0) return -1
            timeUs = ex.sampleTime - t0
            ex.advance()
            return n
        }

        override fun close() {
            try { ex.release() } catch (_: Exception) { }
            try { fd?.close() } catch (_: Exception) { }
        }
    }

    private class FdBytes(private val pfd: ParcelFileDescriptor) : ByteSource {
        override val size: Long = pfd.statSize
        override fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int = Os.pread(pfd.fileDescriptor, buf, off, len, pos)
    }

    private class TsSource(private val pfd: ParcelFileDescriptor, private val ts: TsAudio) : Source {
        override val label = "lector propio de .ts"
        override val mime = MediaFormat.MIMETYPE_AUDIO_AAC
        override val durationUs = 0L
        override var timeUs = 0L; private set
        override val realEnd = true
        private var cfg = ts.firstCfg!!.cfg; private var rate = ts.firstCfg!!.rate; private var ch = ts.firstCfg!!.ch
        private var newCfg = 0; private var newCount = 0
        private var lost0 = 0; private var skip0 = 0L; private var reset0 = 0; private var told = 0

        override fun format(): MediaFormat =
            MediaFormat.createAudioFormat(mime, rate, if (ch == 7) 8 else ch).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf((cfg shr 8).toByte(), cfg.toByte())))
            }

        override fun seek(us: Long) { ts.seek(us) }

        override fun next(buf: ByteBuffer): Int {
            while (true) {
                val f = ts.current() ?: return -1
                if (f.cfg != cfg) {
                    // Solo se cambia de formato si varios trozos seguidos lo confirman (una cabecera suelta es daño)
                    if (f.cfg == newCfg) newCount++ else { newCfg = f.cfg; newCount = 1 }
                    if (newCount >= 3 && f.ch != 0) { cfg = f.cfg; rate = f.rate; ch = f.ch; newCount = 0; return -2 }
                    ts.advance(); continue
                }
                newCount = 0
                if (f.len > buf.capacity()) { ts.advance(); continue }
                buf.clear(); buf.put(f.data, 0, f.len)
                timeUs = f.tUs; val n = f.len
                ts.advance()
                return n
            }
        }

        override fun note(): String {
            if (told >= 40 || (ts.lostChunks == lost0 && ts.skippedBytes == skip0 && ts.resets == reset0)) return ""
            told++
            val parts = ArrayList<String>()
            if (ts.lostChunks > lost0) parts.add("${ts.lostChunks - lost0} trozo(s) de audio incompletos")
            if (ts.skippedBytes > skip0) parts.add("${ts.skippedBytes - skip0} bytes dañados")
            if (ts.resets > reset0) parts.add("las marcas de tiempo se reiniciaron")
            lost0 = ts.lostChunks; skip0 = ts.skippedBytes; reset0 = ts.resets
            return "cerca de " + clock(timeUs) + " el archivo tiene fallas (" + parts.joinToString(", ") + "): se saltó lo dañado y se siguió"
        }

        private fun clock(us: Long): String { val s = us / 1_000_000; return "%d:%02d".format(s / 60, s % 60) }
        override fun close() { try { pfd.close() } catch (_: Exception) { } }
    }

    private val src: Source
    private var codec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()

    var srcRate = 48000; private set
    var channels = 2; private set
    val mime: String get() = src.mime
    val label: String get() = src.label
    val durationUs: Long get() = src.durationUs
    val startSec: Double = startMs / 1000.0

    private var isFloat = false
    private var stepLen = 3.0
    private var draining = false          // se envió el fin al decodificador
    private var restartCodec = false      // …para volver a crearlo con otro formato
    private var outputDone = false
    private var failures = 0
    private val notes = StringBuilder()

    // Hora (µs) de la próxima muestra que se agregue: es la que manda en la línea de tiempo
    private var outUs = startMs * 1000.0
    private var started = false

    // Muestras mono de origen pendientes de convertir (posición fraccional en `pos`)
    private var smp = FloatArray(1 shl 16)
    private var smpLen = 0
    private var pos = 0.0
    // Silencio pendiente (en muestras de origen) y lo decodificado que va después de él
    private var silence = 0.0
    private var held = FloatArray(0)

    /** true cuando el audio terminó porque se acabó el archivo. */
    val ended: String get() = if (!outputDone) "" else if (src.realEnd) "file" else "reader"

    fun takeNote(): String {
        val s = src.note(); if (s.isNotEmpty()) note(s)
        val n = notes.toString(); notes.setLength(0); return n
    }
    private fun note(m: String) { if (notes.isNotEmpty()) notes.append(" | "); notes.append(m) }

    init {
        src = openTs(durMs * 1000) ?: ExtractorSource()
        try { src.seek(startMs * 1000); newCodec() } catch (e: Exception) { close(); throw e }
    }

    private fun openTs(totalUs: Long): Source? {
        val pfd = try { openFd() } catch (_: Exception) { null } ?: return null
        try {
            val b = FdBytes(pfd)
            if (b.size > 0) { val ts = TsAudio(b, totalUs); if (ts.supported) return TsSource(pfd, ts) }
        } catch (_: Exception) { }
        try { pfd.close() } catch (_: Exception) { }
        return null
    }

    private fun newCodec() {
        try { codec?.stop() } catch (_: Exception) { }
        try { codec?.release() } catch (_: Exception) { }
        codec = null
        val f = src.format()
        srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        stepLen = srcRate.toDouble() / OUT_RATE; isFloat = false
        val c = MediaCodec.createDecoderByType(src.mime)
        codec = c
        c.configure(f, null, null, 0)
        c.start()
        draining = false; restartCodec = false
    }

    /** Devuelve hasta `maxSamples` muestras de 16 kHz. Un arreglo vacío significa fin del audio. */
    fun read(maxSamples: Int): ShortArray {
        val out = ShortArray(maxSamples)
        var n = 0
        while (n < maxSamples) {
            // producir todo lo que alcance con lo ya decodificado
            while (n < maxSamples && pos + stepLen <= smpLen) {
                val a = pos.toInt()
                val b = (pos + stepLen).toInt().coerceAtMost(smpLen).coerceAtLeast(a + 1)
                var acc = 0f
                for (i in a until b) acc += smp[i]
                out[n++] = ((acc / (b - a)) * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                pos += stepLen
            }
            if (n >= maxSamples) break
            compact()
            if (silence > 0) {
                // El silencio se cuenta, no se guarda en memoria: un hueco de varios minutos ocuparía cientos de MB
                val k = minOf((silence / stepLen).toInt(), maxSamples - n)
                n += k; silence -= k * stepLen
                if (silence >= stepLen) break
                val rest = silence.toInt(); silence = 0.0
                ensure(smpLen + rest + held.size)
                java.util.Arrays.fill(smp, smpLen, smpLen + rest, 0f); smpLen += rest
                System.arraycopy(held, 0, smp, smpLen, held.size); smpLen += held.size
                held = FloatArray(0)
                continue
            }
            if (outputDone) break
            try { pump() } catch (e: IllegalStateException) {
                // Un trozo dañado puede tumbar el decodificador: se crea otro y se sigue con el trozo siguiente
                if (++failures > 25) throw e
                note("el decodificador falló en un trozo dañado y se reinició")
                newCodec()
            }
        }
        return if (n == maxSamples) out else out.copyOf(n)
    }

    /** Un paso de decodificación: alimenta el decodificador y recoge una salida si está lista. */
    private fun pump() {
        val c = codec!!
        if (!draining) {
            val ii = c.dequeueInputBuffer(10_000)
            if (ii >= 0) {
                val n = src.next(c.getInputBuffer(ii)!!)
                if (n < 0) {
                    restartCodec = n == -2
                    c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    draining = true
                } else c.queueInputBuffer(ii, 0, n, src.timeUs.coerceAtLeast(0L), 0)
            }
        }
        val oi = c.dequeueOutputBuffer(info, 10_000)
        if (oi >= 0) {
            if (info.size > 0) {
                val ob = c.getOutputBuffer(oi)!!
                ob.position(info.offset); ob.limit(info.offset + info.size)
                accept(toMono(ob.slice().order(ByteOrder.nativeOrder())), info.presentationTimeUs)
                failures = 0
            }
            val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            c.releaseOutputBuffer(oi, false)
            if (end) { if (restartCodec) newCodec() else outputDone = true }
        } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val f = c.outputFormat
            if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            stepLen = srcRate.toDouble() / OUT_RATE
        }
    }

    /** Ubica lo decodificado en la línea de tiempo: recorta lo anterior al comienzo pedido y anota los huecos. */
    private fun accept(a: FloatArray, tUs: Long) {
        var from = 0
        if (!started) {
            val before = outUs - tUs
            if (before > 0) from = minOf(a.size.toLong(), (before * srcRate / 1e6).toLong()).toInt()
            if (from >= a.size) return
            started = true
        }
        val gap = if (from > 0) 0.0 else tUs - outUs
        val n = a.size - from
        if (gap > 50_000 && gap < 6 * 3600e6) {
            silence = gap * srcRate / 1e6
            held = if (from == 0) a else a.copyOfRange(from, a.size)
            outUs = tUs.toDouble()
        } else {
            ensure(smpLen + n); System.arraycopy(a, from, smp, smpLen, n); smpLen += n
        }
        outUs += n * 1e6 / srcRate
    }

    /** Convierte la salida intercalada del decodificador a mono flotante. */
    private fun toMono(bb: ByteBuffer): FloatArray {
        val ch = channels.coerceAtLeast(1)
        val frames = if (isFloat) bb.remaining() / 4 / ch else bb.remaining() / 2 / ch
        val o = FloatArray(frames)
        if (isFloat) {
            val fb = bb.asFloatBuffer()
            for (f in 0 until frames) { var s = 0f; for (c in 0 until ch) s += fb.get(); o[f] = s / ch }
        } else {
            val sb = bb.asShortBuffer()
            for (f in 0 until frames) { var s = 0f; for (c in 0 until ch) s += sb.get() / 32768f; o[f] = s / ch }
        }
        return o
    }

    private fun ensure(cap: Int) { if (cap > smp.size) smp = smp.copyOf(maxOf(cap, smp.size * 2)) }

    /** Descarta las muestras ya consumidas para que el búfer no crezca. */
    private fun compact() {
        val drop = pos.toInt()
        if (drop > 0) {
            System.arraycopy(smp, drop, smp, 0, smpLen - drop)
            smpLen -= drop; pos -= drop
        }
    }

    override fun close() {
        try { codec?.stop() } catch (_: Exception) { }
        try { codec?.release() } catch (_: Exception) { }
        try { src.close() } catch (_: Exception) { }
    }
}
