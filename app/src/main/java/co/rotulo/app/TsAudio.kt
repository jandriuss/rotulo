package co.rotulo.app

/** Lectura de un archivo por posición. Es una interfaz para poder probar el lector de .ts fuera de Android. */
interface ByteSource {
    val size: Long
    /** Lee hasta `len` bytes desde `pos`; devuelve cuántos leyó (0 o menos = fin). */
    fun read(pos: Long, buf: ByteArray, off: Int, len: Int): Int
}

/**
 * Lector propio del audio AAC de un archivo .ts (MPEG-TS), sin depender del lector de Android.
 *
 * Por qué existe: en la película de Jaime el lector de Android dejaba de leer siempre en 51:17 de 160:30 y no podía
 * abrir nada después. Muchos .ts descargados son cientos de pedazos pegados: basta un pedazo cortado o dañado para que
 * Android se detenga ahí. Este lector:
 *  - si pierde la alineación de los paquetes, busca el siguiente punto válido y sigue;
 *  - descarta solo el trozo dañado (decenas de milisegundos) y conserva la hora REAL de cada trozo de audio;
 *  - salta a cualquier minuto en el acto, por las marcas de tiempo (PTS), sin recorrer el archivo;
 *  - si las marcas se reinician en medio del archivo, continúa la cuenta sin saltos.
 *
 * Los tiempos van en microsegundos desde el comienzo de la película.
 */
class TsAudio(private val src: ByteSource, private val totalUs: Long = 0L) {

    class Frame {
        var data = ByteArray(2048); var len = 0
        var tUs = 0L
        var aot = 2; var sfi = 4; var ch = 2
        val rate: Int get() = RATES[sfi]
        val cfg: Int get() = (aot shl 11) or (sfi shl 7) or (ch shl 3)
        val durUs: Long get() = 1024L * 1_000_000 / rate
    }

    companion object {
        val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        private const val MASK33 = (1L shl 33) - 1
        private const val MAX_GAP_US = 1_800_000_000L     // un hueco real de más de 30 min no es creíble
        private const val SYNC: Byte = 0x47
        private val SIZES = intArrayOf(188, 192, 204)

        private val CRC = IntArray(256).also { t ->
            for (i in 0 until 256) { var c = i shl 24; repeat(8) { c = if (c < 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }; t[i] = c }
        }
        private fun crcOk(b: ByteArray, off: Int, len: Int): Boolean {
            var c = -1
            for (i in off until off + len) c = (c shl 8) xor CRC[((c ushr 24) xor (b[i].toInt() and 0xff)) and 0xff]
            return c == 0
        }
    }

    // ---- Estado del archivo ----
    private var ps = 0                    // tamaño de paquete: 188, 192 (m2ts) o 204
    private var firstSync = 0L
    private var headPts = -1L             // comienzo de la película (primera marca de audio o video)
    var supported = false; private set    // es un .ts con audio AAC que sabemos leer
    var skippedBytes = 0L; private set    // bytes sin alinear que se saltaron
    var lostChunks = 0; private set       // trozos de audio incompletos que se descartaron
    var resets = 0; private set           // veces que las marcas de tiempo se reiniciaron
    var firstCfg: Frame? = null; private set

    // ---- Lectura secuencial ----
    private val buf = ByteArray(204 * 1280)
    private var bufPos = 0L; private var bl = 0; private var p = 0
    private var eof = false
    private var aligned = false           // tras un salto se cae en medio de un paquete: eso no es daño

    private var pmtPids = HashSet<Int>()
    private var audioPmt = -1
    private var audioPid = -1
    private val sec = ByteArray(4100); private var secLen = 0; private var secPid = -1
    private var lastCc = -1
    private var inPes = false             // dentro de un PES de audio válido

    private var es = ByteArray(1 shl 16); private var eLen = 0; private var ePos = 0
    private var markPos = -1; private var markPts = -1L
    private var locked = false; private var lockCfg = -1

    // ---- Línea de tiempo ----
    private var expected = Long.MIN_VALUE // hora en que debe empezar el siguiente trozo
    private var adj = 0L                  // corrección cuando las marcas se reinician
    private var holdPts = -1L             // marca sospechosa, a la espera de que la siguiente la confirme
    private val hold = ArrayDeque<Frame>()
    private val ready = ArrayDeque<Frame>()
    private val pool = ArrayDeque<Frame>()

    // Puntos de control para saltar cuando las marcas NO son crecientes (posición, hora, corrección)
    private var monotonic: Boolean? = null
    private val ckOff = ArrayList<Long>(); private val ckT = ArrayList<Long>(); private val ckAdj = ArrayList<Long>()
    private var recording = false

    init { if (detect()) { restart(firstSync); findHead() } }

    // ================= Paquetes =================

    private fun syncRun(b: ByteArray, i: Int, n: Int, size: Int, need: Int): Boolean {
        for (k in 0 until need) { val q = i + k * size; if (q >= n) return k >= 3; if (b[q] != SYNC) return false }
        return true
    }

    private fun readFully(pos: Long, b: ByteArray, off: Int, len: Int): Int {
        var n = 0
        while (n < len) { val r = src.read(pos + n, b, off + n, len - n); if (r <= 0) break; n += r }
        return n
    }

    private fun detect(): Boolean {
        val n = readFully(0, buf, 0, buf.size)
        if (n < 188 * 4) return false
        for (i in 0 until minOf(n, 70_000)) {
            if (buf[i] != SYNC) continue
            for (s in SIZES) if (syncRun(buf, i, n, s, 8)) { ps = s; firstSync = i.toLong(); return true }
        }
        return false
    }

    private fun restart(off: Long) {
        bufPos = off; bl = 0; p = 0; eof = false; aligned = false
        secLen = 0; secPid = -1; lastCc = -1; inPes = false
        eLen = 0; ePos = 0; markPos = -1; markPts = -1; locked = false
        expected = Long.MIN_VALUE; adj = 0; holdPts = -1
        while (hold.isNotEmpty()) pool.addLast(hold.removeFirst())
        while (ready.isNotEmpty()) pool.addLast(ready.removeFirst())
    }

    /** Deja al menos `need` bytes desde `p` (salvo al final del archivo). */
    private fun fill(need: Int): Boolean {
        if (bl - p >= need) return true
        if (p > 0) { System.arraycopy(buf, p, buf, 0, bl - p); bufPos += p; bl -= p; p = 0 }
        val n = readFully(bufPos + bl, buf, bl, buf.size - bl)
        bl += n
        return bl - p >= need
    }

    /** Avanza al siguiente paquete alineado: índice en `buf`, o -1 al final. */
    private fun nextPacket(): Int {
        while (true) {
            if (!fill(ps * 3) && bl - p < 188) return -1
            val a = buf[p] == SYNC
            val b = p + ps >= bl || buf[p + ps] == SYNC
            val c = p + 2 * ps >= bl || buf[p + 2 * ps] == SYNC
            if (a && (b || c)) { val i = p; p = minOf(p + ps, bl); aligned = true; return i }
            // Alineación perdida: buscar un byte de sincronía que se repita
            p++; if (aligned) skippedBytes++
            while (true) {
                if (!fill(ps * 5) && bl - p < 188) return -1
                val lim = if (bl - p >= ps * 5) bl - ps * 4 else bl - 187
                while (p < lim && !(buf[p] == SYNC && syncRun(buf, p, bl, ps, 4))) { p++; if (aligned) skippedBytes++ }
                if (p < lim) break
                if (bl - p < 188) return -1
                if (!fill(ps * 5)) { p = bl; return -1 }
            }
        }
    }

    // ================= Tablas (qué pista es el audio) =================

    private fun section(i: Int, end: Int, pusi: Boolean, pid: Int) {
        var q = i
        if (pusi) {
            q += 1 + (buf[i].toInt() and 0xff)
            if (q >= end) return
            secLen = 0; secPid = pid
        } else if (secPid != pid || secLen == 0) return
        val n = minOf(end - q, sec.size - secLen)
        System.arraycopy(buf, q, sec, secLen, n); secLen += n
        if (secLen < 3) return
        val total = 3 + (((sec[1].toInt() and 0x0f) shl 8) or (sec[2].toInt() and 0xff))
        if (secLen < total || total > sec.size) return
        secLen = 0
        if (total < 12 || !crcOk(sec, 0, total)) return
        val tid = sec[0].toInt() and 0xff
        if (pid == 0 && tid == 0) {
            val pids = HashSet<Int>(); var k = 8
            while (k + 4 <= total - 4) {
                val prog = ((sec[k].toInt() and 0xff) shl 8) or (sec[k + 1].toInt() and 0xff)
                if (prog != 0) pids.add(((sec[k + 2].toInt() and 0x1f) shl 8) or (sec[k + 3].toInt() and 0xff))
                k += 4
            }
            if (pids.isNotEmpty()) { pmtPids = pids; if (audioPmt !in pids) audioPmt = -1 }
        } else if (tid == 2) {
            var k = 12 + (((sec[10].toInt() and 0x0f) shl 8) or (sec[11].toInt() and 0xff))
            val aac = ArrayList<Int>()
            while (k + 5 <= total - 4) {
                val type = sec[k].toInt() and 0xff
                val epid = ((sec[k + 1].toInt() and 0x1f) shl 8) or (sec[k + 2].toInt() and 0xff)
                if (type == 0x0F) aac.add(epid)
                k += 5 + (((sec[k + 3].toInt() and 0x0f) shl 8) or (sec[k + 4].toInt() and 0xff))
            }
            if (aac.isEmpty()) return
            if (audioPmt == -1 || audioPmt == pid) {
                audioPmt = pid
                if (audioPid !in aac) { audioPid = aac[0]; lastCc = -1; inPes = false; eLen = 0; ePos = 0; markPos = -1; locked = false }
            }
        }
    }

    private fun ptsAt(b: ByteArray, q: Int): Long =
        ((b[q].toLong() and 0x0E) shl 29) or ((b[q + 1].toLong() and 0xFF) shl 22) or ((b[q + 2].toLong() and 0xFE) shl 14) or
            ((b[q + 3].toLong() and 0xFF) shl 7) or ((b[q + 4].toLong() and 0xFE) shr 1)

    /** Marca de tiempo del PES que empieza en `q` si es de una clase pedida (0xC0 audio, 0xE0 video), o -1. */
    private fun pesPts(b: ByteArray, q: Int, end: Int, audio: Boolean, video: Boolean): Long {
        if (q + 14 > end || b[q] != 0.toByte() || b[q + 1] != 0.toByte() || b[q + 2] != 1.toByte()) return -1
        val sid = b[q + 3].toInt() and 0xff
        if (!((audio && sid in 0xC0..0xDF) || (video && sid in 0xE0..0xEF))) return -1
        if ((b[q + 7].toInt() and 0x80) == 0) return -1
        return ptsAt(b, q + 9)
    }

    /** Hora (µs) de una marca respecto del comienzo; admite que el reloj de 33 bits dé la vuelta. */
    private fun rawUs(pts: Long): Long {
        var d = (pts - headPts) and MASK33
        if (d > (1L shl 32)) d -= (1L shl 33)
        return d * 100 / 9
    }

    // ================= Audio =================

    /** Procesa un paquete. Devuelve false al llegar al final del archivo. */
    private fun step(): Boolean {
        val i = nextPacket()
        if (i < 0) { if (!eof) { eof = true; drain(true); flushHold(false) }; return false }
        val h1 = buf[i + 1].toInt() and 0xff
        val pid = ((h1 and 0x1f) shl 8) or (buf[i + 2].toInt() and 0xff)
        if (pid != audioPid && pid != 0 && pid !in pmtPids) return true
        if (h1 and 0x80 != 0) return true                                  // paquete marcado como dañado
        val h3 = buf[i + 3].toInt() and 0xff
        val pusi = h1 and 0x40 != 0
        val afc = (h3 shr 4) and 3
        var q = i + 4; val end = i + 188
        var disc = false
        if (afc and 2 != 0) {
            val l = buf[q].toInt() and 0xff
            if (l > 0) disc = (buf[q + 1].toInt() and 0x80) != 0
            q += 1 + l
        }
        if (afc and 1 == 0 || q >= end) return true
        if (pid != audioPid) { section(q, end, pusi, pid); return true }
        if (h3 and 0xC0 != 0) return true                                  // cifrado
        val cc = h3 and 0x0f
        val okCc = lastCc < 0 || disc || cc == ((lastCc + 1) and 0x0f)
        if (!okCc && cc == lastCc && !pusi) return true                    // paquete repetido
        lastCc = cc
        if (!okCc) {
            // Faltan paquetes: el trozo que venía armándose quedó incompleto
            drain(true)
            if (eLen > ePos) lostChunks++
            eLen = 0; ePos = 0; markPos = -1; locked = false
            if (!pusi) { inPes = false; return true }
        }
        if (pusi) {
            if (q + 9 > end || buf[q] != 0.toByte() || buf[q + 1] != 0.toByte() || buf[q + 2] != 1.toByte()) { inPes = false; return true }
            val pts = pesPts(buf, q, end, audio = true, video = false).let { if (it >= 0) it else if ((buf[q + 7].toInt() and 0x80) != 0 && q + 14 <= end) ptsAt(buf, q + 9) else -1L }
            q += 9 + (buf[q + 8].toInt() and 0xff)
            inPes = true
            if (ePos > 0) { System.arraycopy(es, ePos, es, 0, eLen - ePos); eLen -= ePos; ePos = 0 }
            markPos = if (pts >= 0) eLen else -1; markPts = pts
            if (recording && pts >= 0) checkpoint(bufPos + i)
            if (q >= end) return true
        }
        if (!inPes) return true
        val n = end - q
        if (eLen + n > es.size) {
            if (ePos > 0) { System.arraycopy(es, ePos, es, 0, eLen - ePos); eLen -= ePos; if (markPos >= 0) markPos = maxOf(0, markPos - ePos); ePos = 0 }
            if (eLen + n > es.size) es = es.copyOf(es.size * 2)
        }
        System.arraycopy(buf, q, es, eLen, n); eLen += n
        drain(false)
        return true
    }

    private fun checkpoint(off: Long) {
        if (expected == Long.MIN_VALUE) return
        if (ckT.isEmpty() || expected - ckT[ckT.size - 1] > 5_000_000) { ckOff.add(off); ckT.add(expected); ckAdj.add(adj) }
    }

    /** Saca los trozos AAC completos (cabecera ADTS) que haya en el búfer. */
    private fun drain(last: Boolean) {
        while (eLen - ePos >= 7) {
            val b0 = es[ePos].toInt() and 0xff; val b1 = es[ePos + 1].toInt() and 0xff
            if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) { ePos++; locked = false; continue }
            val b2 = es[ePos + 2].toInt() and 0xff; val b3 = es[ePos + 3].toInt() and 0xff
            val sfi = (b2 shr 2) and 0x0f
            val ch = ((b2 and 1) shl 2) or (b3 shr 6)
            val flen = ((b3 and 3) shl 11) or ((es[ePos + 4].toInt() and 0xff) shl 3) or ((es[ePos + 5].toInt() and 0xff) shr 5)
            val head = if (b1 and 1 != 0) 7 else 9
            val blocks = es[ePos + 6].toInt() and 3
            if (sfi >= RATES.size || flen <= head || blocks != 0) { ePos++; locked = false; continue }
            val aot = (b2 shr 6) + 1
            val cfg = (aot shl 11) or (sfi shl 7) or (ch shl 3)
            if (eLen - ePos < flen) {
                if (locked && cfg == lockCfg || !last) return   // falta el resto
                ePos++; continue
            }
            if (!(locked && cfg == lockCfg)) {
                // Sin confirmar: la siguiente cabecera debe estar donde termina este trozo
                if (eLen - ePos >= flen + 2) {
                    if ((es[ePos + flen].toInt() and 0xff) != 0xFF || (es[ePos + flen + 1].toInt() and 0xF6) != 0xF0) { ePos++; continue }
                } else if (!last) return
            }
            locked = true; lockCfg = cfg
            val f = pool.removeLastOrNull() ?: Frame()
            f.len = flen - head
            if (f.data.size < f.len) f.data = ByteArray(maxOf(f.len, f.data.size * 2))
            System.arraycopy(es, ePos + head, f.data, 0, f.len)
            f.aot = aot; f.sfi = sfi; f.ch = ch
            var pts = -1L
            if (markPos in 0..ePos) { pts = markPts; markPos = -1 }
            ePos += flen
            timed(f, pts)
        }
    }

    /** Pone la hora a cada trozo. Un salto de las marcas solo se acepta si la marca siguiente lo confirma. */
    private fun timed(f: Frame, pts: Long) {
        if (firstCfg == null) firstCfg = Frame().also { it.aot = f.aot; it.sfi = f.sfi; it.ch = f.ch }
        if (headPts < 0) { hold.addLast(f); return }
        if (expected == Long.MIN_VALUE) {
            if (pts < 0) { pool.addLast(f); return }           // todavía no se sabe la hora
            emit(f, rawUs(pts) + adj); return
        }
        if (pts < 0) { if (holdPts >= 0) hold.addLast(f) else emit(f, expected); return }
        if (holdPts >= 0) {
            // ¿La marca nueva sigue a la sospechosa? Entonces el salto es real
            val span = hold.sumOf { it.durUs }
            flushHold(Math.abs(rawUs(pts) - rawUs(holdPts) - span) < 50_000)
        }
        val cand = rawUs(pts) + adj
        if (Math.abs(cand - expected) <= 60_000) { emit(f, maxOf(cand, expected - 60_000)); return }
        holdPts = pts; hold.addLast(f)
    }

    private fun flushHold(real: Boolean) {
        if (hold.isEmpty()) { holdPts = -1; return }
        if (real) {
            val raw = rawUs(holdPts); val e = expected; val cand = raw + adj
            if (cand > e - 500_000 && cand < e + 2_000_000) expected = maxOf(cand, e - 60_000)   // salto pequeño
            else if (raw > e - 500_000 && raw - e < MAX_GAP_US && (totalUs <= 0 || raw < totalUs + 60_000_000)) {
                adj = 0; expected = maxOf(raw, e - 60_000)     // hueco: el audio sigue más adelante, a su hora
            } else { adj = e - raw; resets++ }                 // las marcas se reiniciaron: se continúa la cuenta
        }
        holdPts = -1
        while (hold.isNotEmpty()) emit(hold.removeFirst(), expected)
    }

    private var mainCfg = -1; private var mainDur = 0L; private var otherCount = 0
    private fun emit(f: Frame, t: Long) {
        f.tUs = t
        // Una cabecera suelta con otra frecuencia es daño: no debe correr la hora de lo que sigue
        if (f.cfg == mainCfg) otherCount = 0
        else if (mainCfg < 0 || ++otherCount >= 3) { mainCfg = f.cfg; mainDur = f.durUs; otherCount = 0 }
        expected = t + mainDur; ready.addLast(f)
    }

    // ================= Uso =================

    /** Comienzo de la película: la primera marca de audio o de video (lo que muestre primero un reproductor). */
    private fun findHead() {
        var a = -1L; var v = -1L; val stop = minOf(src.size, 24L shl 20)
        while (bufPos + p < stop && (a < 0 || v < 0)) {
            val i = nextPacket(); if (i < 0) break
            val h1 = buf[i + 1].toInt() and 0xff
            val pid = ((h1 and 0x1f) shl 8) or (buf[i + 2].toInt() and 0xff)
            val afc = (buf[i + 3].toInt() shr 4) and 3
            var q = i + 4; if (afc and 2 != 0) q += 1 + (buf[q].toInt() and 0xff)
            val end = i + 188
            if (afc and 1 == 0 || q >= end) continue
            if (pid == 0 || pid in pmtPids) { section(q, end, h1 and 0x40 != 0, pid); continue }
            if (h1 and 0x40 == 0) continue
            if (a < 0 && pid == audioPid) { val x = pesPts(buf, q, end, true, false); if (x >= 0) a = x }
            if (v < 0) { val x = pesPts(buf, q, end, false, true); if (x >= 0) v = x }
            if (a >= 0 && bufPos + p > (6L shl 20)) break        // no hay video cerca del comienzo
        }
        if (a < 0) return
        headPts = a
        if (v >= 0) { val d = rawUs(v); if (d < 0 && d > -5_000_000) headPts = v }
        // ¿De verdad hay audio AAC legible?
        restart(firstSync)
        var tries = 0
        while (ready.size < 3 && tries++ < 200_000) if (!step()) break
        val f = ready.firstOrNull()
        supported = f != null && f.ch != 0 && ready.size >= 1
        restart(firstSync)
    }

    /** Primera marca de audio a partir de un byte: (hora µs, posición del paquete) o null. */
    private fun probe(off: Long): LongArray? {
        val b = ByteArray(1 shl 18); var o = off
        repeat(24) {
            val n = readFully(o, b, 0, b.size); if (n < ps * 4) return null
            var i = 0
            while (i < n) {
                if (b[i] != SYNC || !(i + ps >= n || b[i + ps] == SYNC || (i + 2 * ps < n && b[i + 2 * ps] == SYNC))) {
                    i++; while (i < n && !(b[i] == SYNC && syncRun(b, i, n, ps, 4))) i++
                    continue
                }
                if (i + 188 > n) break
                if (b[i + 1].toInt() and 0x40 != 0 && b[i + 1].toInt() and 0x80 == 0) {
                    val afc = (b[i + 3].toInt() shr 4) and 3
                    var q = i + 4; if (afc and 2 != 0) q += 1 + (b[q].toInt() and 0xff)
                    if (afc and 1 != 0) { val x = pesPts(b, q, i + 188, true, false); if (x >= 0) return longArrayOf(rawUs(x), o + i) }
                }
                i += ps
            }
            o += n - ps * 4L
            if (n < b.size) return null
        }
        return null
    }

    /** Muestreo rápido: ¿las marcas de tiempo crecen de principio a fin? Si no, saltar por marcas daría un punto falso. */
    private fun isMonotonic(): Boolean {
        monotonic?.let { return it }
        var ok = true; var last = -1_000_000L
        val n = 96
        for (k in 0 until n) {
            val r = probe(firstSync + (src.size - firstSync) / n * k) ?: continue
            if (r[0] < last - 1_500_000 || r[0] - last > MAX_GAP_US) { ok = false; break }
            last = maxOf(last, r[0])
        }
        monotonic = ok
        return ok
    }

    /** Se prepara para entregar el audio desde `targetUs` (con unos trozos antes, para que el decodificador arranque bien). */
    fun seek(targetUs: Long) {
        val pre = targetUs - 70_000
        if (targetUs <= 0) { restart(firstSync); return }
        if (isMonotonic()) {
            var lo = firstSync; var hi = src.size
            while (hi - lo > (1L shl 18)) {
                val mid = (lo + hi) ushr 1
                val r = probe(mid)
                if (r == null || r[0] >= pre) hi = mid else lo = mid
            }
            restart(lo)
        } else {
            // Marcas que se reinician: se recorre el archivo una vez, guardando puntos de control para los siguientes saltos
            var k = ckT.size - 1
            while (k >= 0 && ckT[k] > pre) k--
            if (k >= 0) { restart(ckOff[k]); adj = ckAdj[k] } else restart(firstSync)
            recording = true
        }
        while (true) {
            val f = peek() ?: break
            if (f.tUs + f.durUs > pre) break
            pool.addLast(ready.removeFirst())
        }
        recording = false
    }

    private fun peek(): Frame? {
        while (ready.isEmpty()) if (!step()) { if (ready.isEmpty()) return null }
        return ready.first()
    }

    /** Siguiente trozo de audio sin consumirlo (null = fin del archivo). */
    fun current(): Frame? = peek()
    /** Consume el trozo actual. */
    fun advance() { if (ready.isNotEmpty()) pool.addLast(ready.removeFirst()) }
}
