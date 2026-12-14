package com.example.roomscan

import com.example.roomscan.core.DepthFrame
import com.example.roomscan.core.Fusion
import com.example.roomscan.core.Glb
import com.example.roomscan.core.Mesh
import com.example.roomscan.core.Mesher
import com.example.roomscan.core.Volume
import com.example.roomscan.core.WalkMap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Виртуальная комната 3x2.5x4 м, снятая изнутри: проверяем всю цепочку до файла. */
class CoreTest {
    private val lo = floatArrayOf(-1.5f, -1.4f, -2f)
    private val hi = floatArrayOf(1.5f, 1.1f, 2f)

    private fun frame(yaw: Float, pitch: Float): DepthFrame {
        val w = 160
        val h = 90
        val f = 110f
        val cy = cos(yaw)
        val sy = sin(yaw)
        val cp = cos(pitch)
        val sp = sin(pitch)
        // поворот по yaw вокруг Y, затем по pitch вокруг своей X; по столбцам
        val pose = floatArrayOf(
            cy, 0f, -sy, 0f,
            sy * sp, cp, cy * sp, 0f,
            sy * cp, -sp, cy * cp, 0f,
            0f, 0f, 0f, 1f,
        )
        val depth = ShortArray(w * h)
        val dir = FloatArray(3)
        for (v in 0 until h) for (u in 0 until w) {
            val x = (u - w / 2f) / f
            val y = -(v - h / 2f) / f
            for (c in 0..2) dir[c] = pose[c] * x + pose[4 + c] * y - pose[8 + c]
            var t = Float.MAX_VALUE
            for (c in 0..2) {
                if (dir[c] > 1e-6f) t = minOf(t, hi[c] / dir[c])
                if (dir[c] < -1e-6f) t = minOf(t, lo[c] / dir[c])
            }
            depth[v * w + u] = (t * 1000).toInt().toShort()
        }
        return DepthFrame(
            w, h, depth, ByteArray(w * h) { -1 }, f, f, w / 2f, h / 2f, pose,
            IntArray(w * h) { 0xC86432 }, w, h,
        )
    }

    private val mesh: Mesh by lazy {
        val volume = Volume()
        repeat(2) {
            for (pitch in floatArrayOf(-1.3f, -0.6f, 0f, 0.6f, 1.3f)) {
                for (step in 0 until 12) volume.integrate(frame(step * 0.5236f, pitch))
            }
        }
        assertTrue(volume.points.values.sumOf { it.size / 4 } > 10000)
        Mesher.build(volume)
    }

    @Test
    fun meshLiesOnWallsAndFacesInside() {
        assertTrue(mesh.triangleCount > 20000)
        var good = 0
        var inward = 0
        for (v in 0 until mesh.vertexCount) {
            var best = Float.MAX_VALUE
            var expected = 0f
            for (c in 0..2) {
                val p = mesh.positions[v * 3 + c]
                if (abs(p - lo[c]) < best) {
                    best = abs(p - lo[c])
                    expected = mesh.normals[v * 3 + c]
                }
                if (abs(p - hi[c]) < best) {
                    best = abs(p - hi[c])
                    expected = -mesh.normals[v * 3 + c]
                }
            }
            if (best < 0.04f) good++
            if (expected > 0f) inward++
        }
        assertTrue("на стенах $good из ${mesh.vertexCount}", good > mesh.vertexCount * 0.95)
        assertTrue("внутрь $inward из ${mesh.vertexCount}", inward > mesh.vertexCount * 0.95)
        assertEquals(-1.4f, mesh.floorY, 0.06f)
        val red = mesh.colors.count { (it shr 16 and 255) in 198..201 }
        assertTrue(red > mesh.vertexCount * 0.95)
    }

    @Test
    fun saveLoadRoundTrip() {
        val out = ByteArrayOutputStream()
        mesh.save(out)
        val loaded = Mesh.load(ByteArrayInputStream(out.toByteArray()))
        assertArrayEquals(mesh.positions, loaded.positions, 0f)
        assertArrayEquals(mesh.colors, loaded.colors)
        assertArrayEquals(mesh.indices, loaded.indices)
    }

    @Test
    fun glbHeaderAndLengths() {
        val out = ByteArrayOutputStream()
        Glb.write(mesh, out)
        val data = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x46546C67, data.getInt(0))
        assertEquals(out.size(), data.getInt(8))
        val json = data.getInt(12)
        assertEquals(0, json % 4)
        assertEquals(out.size(), 28 + json + data.getInt(20 + json))
        out.toByteArray().let { java.io.File("build").mkdirs(); java.io.File("build/test-room.glb").writeBytes(it) }
    }

    @Test
    fun wallsStopTheWalker() {
        val map = WalkMap(mesh)
        var x = 0f
        var z = 0f
        repeat(100) { map.move(x, z, 0.05f, 0f).let { x = it.first; z = it.second } }
        assertTrue("дошли до $x", x > 1.2f && x < 1.55f)
    }

    @Test
    fun fusionFillsBlankWallsInMetres() {
        // камера смотрит в угол; ARCore видит только левую половину кадра
        val truth = frame(0.6f, 0f)
        val w = truth.width
        val metres = FloatArray(truth.depthMm.size) { truth.depthMm[it] * 0.001f }
        val net = FloatArray(metres.size) { 3f / metres[it] - 0.4f }
        val confidence = ByteArray(metres.size) { if (it % w < w / 2) 200.toByte() else 0 }
        val depth = ShortArray(metres.size) { if (confidence[it] == 0.toByte()) 0 else truth.depthMm[it] }
        val sparse = DepthFrame(
            w, truth.height, depth, confidence, truth.fx, truth.fy, truth.cx, truth.cy,
            truth.pose, truth.color, truth.colorWidth, truth.colorHeight,
        )
        val fused = Fusion.fuse(sparse, net)!!
        var filled = 0
        for (i in metres.indices) {
            if (i % w < w / 2 || fused.confidence[i].toInt() == 0) continue
            filled++
            assertEquals(metres[i], fused.depthMm[i] * 0.001f, metres[i] * 0.03f)
        }
        assertTrue("заполнено $filled", filled > metres.size * 0.4)
    }
}
