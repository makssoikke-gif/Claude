package com.example.xszvideo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.math.abs

/** Нейросетевой апскейл кадра плитками 128x128 (с полем 10 пикселей), потом точная подгонка к нужному размеру. */
class Sr(private val nn: Nn, private val model: String) {
    private val tile = 128
    private val pad = 10
    private val core = tile - 2 * pad
    private var net: Net? = null
    private val resizers = HashMap<Long, Resizer>()
    private val post = Executors.newFixedThreadPool(2) { r -> Thread(r, "xsz-sr-post").apply { isDaemon = true } }

    val label get() = net?.label ?: ""

    private fun input() = ByteBuffer.allocateDirect(3 * tile * tile * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun spec(): Spec {
        val probe = input()
        for (j in 0 until tile) for (i in 0 until tile) {
            val at = j * tile + i
            val ring = if ((i - 64) * (i - 64) + (j - 64) * (j - 64) < 900) 0.3f else 0f
            probe.put(at, 0.2f + 0.5f * i / tile + ring)
            probe.put(tile * tile + at, 0.2f + 0.5f * j / tile)
            probe.put(2 * tile * tile + at, if ((i / 8 + j / 8) % 2 == 0) 0.35f else 0.6f)
        }
        return Spec(model, longArrayOf(1, 3, tile.toLong(), tile.toLong()), probe, 0.04f) { a, b ->
            var sum = 0f
            val n = a.remaining()
            for (i in 0 until n) sum += abs(a.get(a.position() + i).coerceIn(0f, 1f) - b.get(b.position() + i).coerceIn(0f, 1f))
            sum / n
        }
    }

    fun prepare(engine: Int) {
        if (net == null) net = nn.open(spec(), "Апскейл ($model)", engine)
    }

    private fun fill(input: FloatBuffer, src: RgbImage, view: ByteBuffer, x: Int, y: Int) {
        val w = src.width
        val h = src.height
        val plane = tile * tile
        for (j in 0 until tile) {
            val row = (y - pad + j).coerceIn(0, h - 1) * w
            for (i in 0 until tile) {
                val p = (row + (x - pad + i).coerceIn(0, w - 1)) * 3
                val at = j * tile + i
                input.put(at, (view.get(p).toInt() and 255) / 255f)
                input.put(plane + at, (view.get(p + 1).toInt() and 255) / 255f)
                input.put(2 * plane + at, (view.get(p + 2).toInt() and 255) / 255f)
            }
        }
    }

    /** src -> dst любого размера. cancelled проверяется между плитками, tick вызывается после каждой. */
    fun run(src: RgbImage, dst: RgbImage, cancelled: () -> Boolean, tick: (done: Int, total: Int) -> Unit) {
        val n = net ?: error("сеть не открыта")
        val input = input()
        val view = src.mem.view()
        val total = ((src.width + core - 1) / core) * ((src.height + core - 1) / core)
        val limit = Semaphore(4)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        var done = 0
        var ty = 0
        while (ty < src.height) {
            var tx = 0
            while (tx < src.width) {
                if (cancelled()) throw CancelledException()
                nn.cool()
                fill(input, src, view, tx, ty)
                val cw = minOf(core, src.width - tx)
                val ch = minOf(core, src.height - ty)
                val x0 = (tx.toLong() * dst.width / src.width).toInt()
                val x1 = ((tx + cw).toLong() * dst.width / src.width).toInt()
                val y0 = (ty.toLong() * dst.height / src.height).toInt()
                val y1 = ((ty + ch).toLong() * dst.height / src.height).toInt()
                // сразу копируем нужную часть выхода в байты: буфер сети живёт только внутри run
                val bytes = n.run(input) { out ->
                    val scale = Math.round(Math.sqrt(out.remaining() / 3.0)).toInt() / tile
                    val o = tile * scale
                    val w = cw * scale
                    val h = ch * scale
                    val result = ByteArray(w * h * 3)
                    val base = pad * scale
                    val plane = o * o
                    for (j in 0 until h) {
                        var q = j * w * 3
                        val row = (base + j) * o + base
                        for (i in 0 until w) {
                            for (c in 0..2) {
                                val v = (out.get(c * plane + row + i) * 255f + 0.5f).toInt()
                                result[q++] = (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
                            }
                        }
                    }
                    Triple(result, w, h)
                }
                limit.acquire()
                post.execute {
                    try {
                        place(bytes.first, bytes.second, bytes.third, dst, x0, y0, x1 - x0, y1 - y0)
                    } catch (t: Throwable) {
                        failures.add(t)
                    } finally {
                        limit.release()
                    }
                }
                tick(++done, total)
                tx += core
            }
            ty += core
        }
        limit.acquire(4)
        limit.release(4)
        failures.peek()?.let { throw it }
    }

    private fun place(data: ByteArray, w: Int, h: Int, dst: RgbImage, x0: Int, y0: Int, tw: Int, th: Int) {
        val view = dst.mem.view()
        if (tw == w && th == h) {
            for (j in 0 until h) { view.position(((y0 + j) * dst.width + x0) * 3); view.put(data, j * w * 3, w * 3) }
            return
        }
        val key = ((w.toLong() * 4096 + h) * 4096 + tw) * 4096 + th
        val r = synchronized(resizers) { resizers.getOrPut(key) { Resizer(w, h, tw, th) } }
        r.run(false, { y, out -> System.arraycopy(data, y * w * 3, out, 0, w * 3) },
            { y, row -> view.position(((y0 + y) * dst.width + x0) * 3); view.put(row, 0, tw * 3) })
    }

    fun close() {
        post.shutdownNow()
    }
}

class CancelledException : RuntimeException("отменено")
