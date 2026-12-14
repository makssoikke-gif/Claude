package com.example.roomscan.core

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/** Экспорт в glTF Binary с цветом вершин. Пол переносится на высоту 0. */
object Glb {
    fun write(mesh: Mesh, out: OutputStream) {
        require(mesh.vertexCount > 0 && mesh.indices.isNotEmpty()) { "Модель пустая" }
        val n = mesh.vertexCount
        val vec3 = n * 12
        val indexBytes = mesh.indices.size * 4
        val binSize = vec3 * 3 + indexBytes
        val bin = ByteBuffer.allocate(binSize).order(ByteOrder.LITTLE_ENDIAN)
        val min = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        val max = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        val floorY = mesh.floorY
        for (v in 0 until n) for (c in 0..2) {
            val p = mesh.positions[v * 3 + c] - if (c == 1) floorY else 0f
            bin.putFloat(p)
            if (p < min[c]) min[c] = p
            if (p > max[c]) max[c] = p
        }
        for (v in 0 until n) {
            val i = v * 3
            val empty = mesh.normals[i] == 0f && mesh.normals[i + 1] == 0f && mesh.normals[i + 2] == 0f
            bin.putFloat(mesh.normals[i])
            bin.putFloat(if (empty) 1f else mesh.normals[i + 1])
            bin.putFloat(mesh.normals[i + 2])
        }
        // в glTF цвета вершин линейные, а с камеры приходит sRGB
        val linear = FloatArray(256) {
            val s = it / 255f
            if (s <= 0.04045f) s / 12.92f else ((s + 0.055f) / 1.055f).pow(2.4f)
        }
        for (c in mesh.colors) {
            bin.putFloat(linear[c shr 16 and 255])
            bin.putFloat(linear[c shr 8 and 255])
            bin.putFloat(linear[c and 255])
        }
        for (i in mesh.indices) bin.putInt(i)

        val json = """{"asset":{"version":"2.0","generator":"Room Scan"},
"scene":0,"scenes":[{"nodes":[0]}],"nodes":[{"mesh":0,"name":"Room"}],
"meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"COLOR_0":2},"indices":3,"material":0}]}],
"materials":[{"doubleSided":true,"pbrMetallicRoughness":{"metallicFactor":0,"roughnessFactor":1}}],
"buffers":[{"byteLength":$binSize}],
"bufferViews":[
{"buffer":0,"byteOffset":0,"byteLength":$vec3,"target":34962},
{"buffer":0,"byteOffset":$vec3,"byteLength":$vec3,"target":34962},
{"buffer":0,"byteOffset":${vec3 * 2},"byteLength":$vec3,"target":34962},
{"buffer":0,"byteOffset":${vec3 * 3},"byteLength":$indexBytes,"target":34963}],
"accessors":[
{"bufferView":0,"componentType":5126,"count":$n,"type":"VEC3","min":[${min.joinToString(",")}],"max":[${max.joinToString(",")}]},
{"bufferView":1,"componentType":5126,"count":$n,"type":"VEC3"},
{"bufferView":2,"componentType":5126,"count":$n,"type":"VEC3"},
{"bufferView":3,"componentType":5125,"count":${mesh.indices.size},"type":"SCALAR"}]}""".toByteArray()

        val jsonPadded = (json.size + 3) / 4 * 4
        val head = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        head.putInt(0x46546C67).putInt(2).putInt(12 + 8 + jsonPadded + 8 + binSize)
        head.putInt(jsonPadded).putInt(0x4E4F534A)
        out.write(head.array())
        out.write(json)
        repeat(jsonPadded - json.size) { out.write(' '.code) }
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(binSize).putInt(0x004E4942).array())
        out.write(bin.array())
        out.flush()
    }
}
