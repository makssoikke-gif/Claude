package com.example.roomscan

import com.example.roomscan.core.DepthFilter
import com.example.roomscan.core.DepthFrame
import com.example.roomscan.core.Fusion
import com.example.roomscan.core.Glb
import com.example.roomscan.core.MeshRepair
import com.example.roomscan.core.Mesh
import com.example.roomscan.core.Mesher
import com.example.roomscan.core.Texturing
import com.example.roomscan.core.View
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

    @Test
    fun texturingCoversMeshAndExports() {
        val views = ArrayList<View>()
        for (pitch in floatArrayOf(-1.3f, -0.6f, 0f, 0.6f, 1.3f)) for (step in 0 until 12) {
            val pose = frame(step * 0.5236f, pitch).pose
            views.add(View(pose, 880f, 880f, 640f, 360f, 1280, 720, IntArray(160 * 90) { 0x643219 }, 160, 90))
        }
        val atlas = Texturing.build(mesh, views, 2048, 3)
        val out = atlas.mesh
        assertEquals(mesh.triangleCount, out.triangleCount)
        val textured = out.groups.filter { it.page >= 0 }.sumOf { it.count } / 3
        assertTrue("с текстурой $textured из ${out.triangleCount}", textured > out.triangleCount * 0.9)
        assertTrue("кусков ${atlas.blits.size}", atlas.blits.size < 3000)
        assertTrue(out.uvs.all { it in 0f..1f })
        for (b in atlas.blits) {
            assertTrue(b.dstX + b.dstW <= 2048 && b.dstY + b.dstH <= 2048 && b.page < 3)
            assertTrue(b.srcX >= 0 && b.srcY >= 0 && b.srcX + b.srcW <= 1280 && b.srcY + b.srcH <= 720)
        }
        // картинка вдвое темнее модели: яркость подтягивается в пределах допуска
        assertEquals(1.4f, atlas.blits.first().gain[0], 0.01f)
        val saved = ByteArrayOutputStream().also { out.save(it) }
        val loaded = Mesh.load(ByteArrayInputStream(saved.toByteArray()))
        assertArrayEquals(out.uvs, loaded.uvs, 0f)
        assertEquals(out.groups.size, loaded.groups.size)
        val glb = ByteArrayOutputStream()
        Glb.write(loaded, glb, List(loaded.pageCount) { ByteArray(101) })
        val data = ByteBuffer.wrap(glb.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(glb.size(), data.getInt(8))
        assertEquals(glb.size(), 28 + data.getInt(12) + data.getInt(20 + data.getInt(12)))
    }

    @Test
    fun miniBoxKeepsOnlyObjectAndPreviewMatches() {
        val volume = Volume()
        volume.box = floatArrayOf(0f, -1.4f, 0f, 0.5f)
        volume.meshWanted = true
        repeat(3) { volume.integrate(frame(0f, -1.3f)) }
        val small = Mesher.build(volume, minPieceTriangles = 10)
        assertTrue(small.triangleCount > 500)
        for (v in 0 until small.vertexCount) {
            assertTrue(abs(small.positions[v * 3]) < 0.56f && abs(small.positions[v * 3 + 2]) < 0.56f)
        }
        var up = 0
        var total = 0
        for (data in volume.meshes.values) for (i in data.indices step 7) {
            total++
            if (data[i + 4] > 0.9f) up++
        }
        assertTrue("вверх $up из $total", total > 1000 && up > total * 0.95)
        // пол вырезан целиком
        assertEquals(0, small.withoutBelow(-1.3f).triangleCount)
    }

    @Test
    fun flyingPixelsAreDropped() {
        val clean = frame(0f, 0f)
        val depth = clean.depthMm.copyOf()
        val at = 45 * clean.width + 80
        depth[at] = (depth[at] / 2).toShort()
        val noisy = DepthFrame(
            clean.width, clean.height, depth, clean.confidence, clean.fx, clean.fy, clean.cx, clean.cy,
            clean.pose, clean.color, clean.colorWidth, clean.colorHeight,
        )
        val filtered = DepthFilter.removeFlying(noisy)
        assertEquals(0, filtered.confidence[at].toInt())
        assertTrue(filtered.confidence.count { it.toInt() == 0 } < 20)
    }

    private fun boundaryEdges(m: Mesh): Int {
        val set = HashSet<Long>()
        for (t in m.indices.indices step 3) for (i in 0..2) set.add((m.indices[t + i].toLong() shl 32) or m.indices[t + (i + 1) % 3].toLong())
        return set.count { !set.contains(((it and 0xffffffffL) shl 32) or (it shr 32)) }
    }

    @Test
    fun holesAreFilledButBigGapsStay() {
        val keep = ArrayList<Int>()
        for (t in mesh.indices.indices step 3) {
            val a = mesh.indices[t] * 3
            // дырка на стене x = 1.5 радиусом 0.25 м
            val inHole = abs(mesh.positions[a] - 1.5f) < 0.1f && abs(mesh.positions[a + 1]) < 0.25f && abs(mesh.positions[a + 2]) < 0.25f
            if (!inHole) for (i in 0..2) keep.add(mesh.indices[t + i])
        }
        val holey = Mesh(mesh.positions, mesh.colors, keep.toIntArray())
        val before = boundaryEdges(holey)
        assertTrue("дырка не появилась: $before", before > boundaryEdges(mesh) + 10)
        val filled = MeshRepair.fillHoles(holey, 3f)
        assertTrue("после ${boundaryEdges(filled)}", boundaryEdges(filled) <= boundaryEdges(mesh))
        // слишком большой периметр - не трогаем
        assertEquals(before, boundaryEdges(MeshRepair.fillHoles(holey, 0.2f)))
    }

    @Test
    fun noisyWallsBecomeFlat() {
        val random = java.util.Random(3)
        val noisy = Mesh(
            FloatArray(mesh.positions.size) { mesh.positions[it] + (random.nextFloat() - 0.5f) * 0.03f },
            mesh.colors, mesh.indices,
        )
        fun error(m: Mesh): Float {
            var sum = 0f
            for (v in 0 until m.vertexCount) {
                var best = Float.MAX_VALUE
                for (c in 0..2) {
                    best = minOf(best, abs(m.positions[v * 3 + c] - lo[c]), abs(m.positions[v * 3 + c] - hi[c]))
                }
                sum += best
            }
            return sum / m.vertexCount
        }
        val snapped = MeshRepair.snapPlanes(noisy, 0.05f)
        assertTrue("${error(noisy)} -> ${error(snapped)}", error(snapped) < error(noisy) * 0.3f)
    }
}
