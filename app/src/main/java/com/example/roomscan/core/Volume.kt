package com.example.roomscan.core

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Один кадр глубины. [pose] - матрица «камера -> мир» 4x4 по столбцам (как в OpenGL):
 * камера смотрит в -Z, +Y вверх. Интринсики заданы в пикселях карты глубины.
 * Цвет может быть другого разрешения, но покрывает то же поле зрения.
 */
class DepthFrame(
    val width: Int,
    val height: Int,
    val depthMm: ShortArray,
    val confidence: ByteArray,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val pose: FloatArray,
    val color: IntArray,
    val colorWidth: Int,
    val colorHeight: Int,
)

/** Блок 8x8x8 вокселей: расстояние до поверхности (TSDF), вес и цвет. */
class Block(val bx: Int, val by: Int, val bz: Int) {
    val tsdf = FloatArray(VOXELS)
    val weight = FloatArray(VOXELS)
    val rgb = FloatArray(VOXELS * 3)
    val colorWeight = FloatArray(VOXELS)
    @Volatile var dirty = false

    companion object {
        const val SIZE = 8
        const val VOXELS = SIZE * SIZE * SIZE
    }
}

class Volume(
    val voxel: Float = 0.03f,
    private val maxDepth: Float = 4.5f,
    private val minConfidence: Int = MIN_CONFIDENCE,
    private val maxBlocks: Int = 24000,
    private val truncationBase: Float = 0.06f,
    private val truncationSlope: Float = 0.02f,
) {
    /** Для мини-скана: всё вне куба (центр x, y, z и половина стороны) отбрасывается. */
    @Volatile var box: FloatArray? = null

    /** Треугольники по блокам для показа меша во время скана: x, y, z, нормаль, вес. */
    val meshes = ConcurrentHashMap<Long, FloatArray>()

    @Volatile var meshWanted = false
    private var meshWasWanted = false

    val blocks = ConcurrentHashMap<Long, Block>()

    /** Точки поверхности по блокам: x, y, z, вес - для показа поверх камеры. */
    val points = ConcurrentHashMap<Long, FloatArray>()

    val isFull get() = blocks.size >= maxBlocks

    private val blockMeters = voxel * Block.SIZE

    /** Построить меш для показа по всему объёму (когда скан на паузе). */
    fun refreshPreview() {
        blocks.values.toList().parallelStream().forEach { meshes[key(it.bx, it.by, it.bz)] = Mesher.preview(this, it) }
        meshWasWanted = true
    }

    private fun truncation(depth: Float) = truncationBase + truncationSlope * depth

    private fun inBox(x: Float, y: Float, z: Float, margin: Float = 0f): Boolean {
        val b = box ?: return true
        val half = b[3] + margin
        return abs(x - b[0]) <= half && abs(y - b[1]) <= half && abs(z - b[2]) <= half
    }

    fun integrate(raw: DepthFrame) {
        val frame = DepthFilter.removeFlying(raw)
        allocate(frame)
        val visible = blocks.values.filter { isVisible(it, frame) }
        visible.parallelStream().forEach { update(it, frame) }
        val changed = visible.filter { it.dirty }
        changed.parallelStream().forEach { extractPoints(it) }
        val wanted = meshWanted
        if (wanted) {
            // меш только что включили: строим весь, дальше лишь изменившиеся блоки
            val stale = if (meshWasWanted) changed else blocks.values.toList()
            stale.parallelStream().forEach { meshes[key(it.bx, it.by, it.bz)] = Mesher.preview(this, it) }
        }
        meshWasWanted = wanted
    }

    private fun allocate(f: DepthFrame) {
        val m = f.pose
        var lastKey = Long.MIN_VALUE
        for (v in 0 until f.height step 2) {
            for (u in 0 until f.width step 2) {
                val i = v * f.width + u
                if ((f.confidence[i].toInt() and 255) < minConfidence) continue
                val d = (f.depthMm[i].toInt() and 0xffff) * 0.001f
                if (d < MIN_DEPTH || d > maxDepth) continue
                val trunc = truncation(d)
                for (step in -1..1) {
                    val z = d + step * trunc
                    val x = (u - f.cx) / f.fx * z
                    val y = -(v - f.cy) / f.fy * z
                    val wx = m[0] * x + m[4] * y - m[8] * z + m[12]
                    val wy = m[1] * x + m[5] * y - m[9] * z + m[13]
                    val wz = m[2] * x + m[6] * y - m[10] * z + m[14]
                    if (!inBox(wx, wy, wz, truncationBase)) continue
                    val bx = floor(wx / blockMeters).toInt()
                    val by = floor(wy / blockMeters).toInt()
                    val bz = floor(wz / blockMeters).toInt()
                    val key = key(bx, by, bz)
                    if (key == lastKey) continue
                    lastKey = key
                    if (!blocks.containsKey(key) && blocks.size < maxBlocks) blocks[key] = Block(bx, by, bz)
                }
            }
        }
    }

    private fun isVisible(b: Block, f: DepthFrame): Boolean {
        val m = f.pose
        val dx = (b.bx + 0.5f) * blockMeters - m[12]
        val dy = (b.by + 0.5f) * blockMeters - m[13]
        val dz = (b.bz + 0.5f) * blockMeters - m[14]
        val x = m[0] * dx + m[1] * dy + m[2] * dz
        val y = m[4] * dx + m[5] * dy + m[6] * dz
        val z = -(m[8] * dx + m[9] * dy + m[10] * dz)
        val radius = blockMeters * 0.87f
        if (z < -radius || z > maxDepth + radius + 0.2f) return false
        val zz = max(z, 0.1f)
        val u = f.fx * x / zz + f.cx
        val v = -f.fy * y / zz + f.cy
        val margin = f.fx * radius / zz
        return u > -margin && u < f.width + margin && v > -margin && v < f.height + margin
    }

    private fun update(b: Block, f: DepthFrame) {
        val m = f.pose
        var changed = false
        var i = 0
        for (k in 0 until Block.SIZE) for (j in 0 until Block.SIZE) for (h in 0 until Block.SIZE) {
            val index = i++
            if (!inBox((b.bx * Block.SIZE + h) * voxel, (b.by * Block.SIZE + j) * voxel, (b.bz * Block.SIZE + k) * voxel)) continue
            val dx = (b.bx * Block.SIZE + h) * voxel - m[12]
            val dy = (b.by * Block.SIZE + j) * voxel - m[13]
            val dz = (b.bz * Block.SIZE + k) * voxel - m[14]
            val z = -(m[8] * dx + m[9] * dy + m[10] * dz)
            if (z < MIN_DEPTH) continue
            val x = m[0] * dx + m[1] * dy + m[2] * dz
            val y = m[4] * dx + m[5] * dy + m[6] * dz
            val u = f.fx * x / z + f.cx
            val v = -f.fy * y / z + f.cy
            if (u < -0.5f || v < -0.5f || u >= f.width - 0.5f || v >= f.height - 0.5f) continue
            val pixel = (v + 0.5f).toInt() * f.width + (u + 0.5f).toInt()
            val conf = f.confidence[pixel].toInt() and 255
            if (conf < minConfidence) continue
            val d = (f.depthMm[pixel].toInt() and 0xffff) * 0.001f
            if (d < MIN_DEPTH || d > maxDepth) continue
            val trunc = truncation(d)
            val sdf = d - z
            if (sdf < -trunc) continue
            // свободное пространство только стирает шум в уже созданных блоках
            val value = min(1f, sdf / trunc)
            // тёмные пиксели глубина измеряет хуже всего: им меньше веры
            var w = conf / 255f / max(1f, d * d * 0.5f) * darkness(f, u, v)
            val old = b.weight[index]
            // «впереди пусто» не стирает поверхность, которую уже много раз видели: так на тёмном предмете не рождается яма
            if (old > SETTLED && b.tsdf[index] < 0.25f && value > 0.5f) w *= 0.15f
            // догадка нейросети не спорит с тем, что уже много раз измерено: иначе стены пухнут
            if (conf == Fusion.NET_CONFIDENCE && old > SETTLED && abs(value - b.tsdf[index]) > 0.5f) continue
            b.tsdf[index] = (b.tsdf[index] * old + value * w) / (old + w)
            // потолок веса: новые проходы продолжают уточнять поверхность
            b.weight[index] = min(MAX_WEIGHT, old + w)
            if (sdf < trunc) addColor(b, index, f, u, v, w)
            changed = true
        }
        if (changed) b.dirty = true
    }

    private fun darkness(f: DepthFrame, u: Float, v: Float): Float {
        val cu = ((u + 0.5f) / f.width * f.colorWidth).toInt().coerceIn(0, f.colorWidth - 1)
        val cv = ((v + 0.5f) / f.height * f.colorHeight).toInt().coerceIn(0, f.colorHeight - 1)
        val c = f.color[cv * f.colorWidth + cu]
        val luma = 0.3f * (c shr 16 and 255) + 0.59f * (c shr 8 and 255) + 0.11f * (c and 255)
        return (luma / 70f).coerceIn(0.25f, 1f)
    }

    private fun addColor(b: Block, index: Int, f: DepthFrame, u: Float, v: Float, w: Float) {
        val cu = ((u + 0.5f) / f.width * f.colorWidth).toInt().coerceIn(0, f.colorWidth - 1)
        val cv = ((v + 0.5f) / f.height * f.colorHeight).toInt().coerceIn(0, f.colorHeight - 1)
        val c = f.color[cv * f.colorWidth + cu]
        val old = b.colorWeight[index]
        val sum = old + w
        b.rgb[index * 3] = (b.rgb[index * 3] * old + (c shr 16 and 255) * w) / sum
        b.rgb[index * 3 + 1] = (b.rgb[index * 3 + 1] * old + (c shr 8 and 255) * w) / sum
        b.rgb[index * 3 + 2] = (b.rgb[index * 3 + 2] * old + (c and 255) * w) / sum
        b.colorWeight[index] = min(MAX_WEIGHT, sum)
    }

    private fun extractPoints(b: Block) {
        b.dirty = false
        val out = FloatArray(Block.VOXELS * 4)
        var n = 0
        val s = Block.SIZE
        for (k in 0 until s) for (j in 0 until s) for (h in 0 until s) {
            val index = (k * s + j) * s + h
            val w = b.weight[index]
            if (w < POINT_WEIGHT) continue
            val a = b.tsdf[index]
            for (axis in 0..2) {
                val gx = b.bx * s + h + if (axis == 0) 1 else 0
                val gy = b.by * s + j + if (axis == 1) 1 else 0
                val gz = b.bz * s + k + if (axis == 2) 1 else 0
                val other = blockAt(gx, gy, gz) ?: continue
                val o = localIndex(gx, gy, gz)
                if (other.weight[o] < POINT_WEIGHT) continue
                val c = other.tsdf[o]
                if ((a < 0f) == (c < 0f)) continue
                val t = a / (a - c)
                out[n] = (b.bx * s + h + if (axis == 0) t else 0f) * voxel
                out[n + 1] = (b.by * s + j + if (axis == 1) t else 0f) * voxel
                out[n + 2] = (b.bz * s + k + if (axis == 2) t else 0f) * voxel
                out[n + 3] = min(w, other.weight[o])
                n += 4
                break
            }
        }
        points[key(b.bx, b.by, b.bz)] = out.copyOf(n)
    }

    fun blockAt(x: Int, y: Int, z: Int): Block? =
        blocks[key(x shr 3, y shr 3, z shr 3)]

    fun localIndex(x: Int, y: Int, z: Int) = ((z and 7) * 8 + (y and 7)) * 8 + (x and 7)

    companion object {
        const val MIN_DEPTH = 0.2f
        const val MIN_CONFIDENCE = 40
        const val MAX_WEIGHT = 40f
        const val POINT_WEIGHT = 0.25f
        private const val SETTLED = 2f

        fun key(x: Int, y: Int, z: Int): Long =
            ((x + OFFSET).toLong() shl 42) or ((y + OFFSET).toLong() shl 21) or (z + OFFSET).toLong()

        private const val OFFSET = 1 shl 20

        fun length(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)
    }
}
