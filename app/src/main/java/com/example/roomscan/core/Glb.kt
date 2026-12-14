package com.example.roomscan.core

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/** Экспорт в glTF Binary. Пол переносится на высоту 0; текстуры (JPEG) вкладываются в файл. */
object Glb {
    fun write(mesh: Mesh, out: OutputStream, textures: List<ByteArray> = emptyList()) {
        require(mesh.vertexCount > 0 && mesh.indices.isNotEmpty()) { "Модель пустая" }
        require(textures.size >= mesh.pageCount) { "Не хватает файлов текстур" }
        val n = mesh.vertexCount
        val vec3 = n * 12
        val vec2 = n * 8
        val indexBytes = mesh.indices.size * 4
        val pages = textures.take(mesh.pageCount)
        val binSize = vec3 * 3 + vec2 + indexBytes + pages.sumOf { padded(it.size) }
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
        for (uv in mesh.uvs) bin.putFloat(uv)
        for (i in mesh.indices) bin.putInt(i)

        val views = ArrayList<String>()
        fun view(offset: Int, length: Int, target: Int?): Int {
            views.add("""{"buffer":0,"byteOffset":$offset,"byteLength":$length""" + (target?.let { ""","target":$it""" } ?: "") + "}")
            return views.size - 1
        }
        view(0, vec3, 34962)
        view(vec3, vec3, 34962)
        view(vec3 * 2, vec3, 34962)
        view(vec3 * 3, vec2, 34962)
        view(vec3 * 3 + vec2, indexBytes, 34963)
        var offset = vec3 * 3 + vec2 + indexBytes
        val images = pages.map { jpeg ->
            bin.position(offset)
            bin.put(jpeg)
            val index = view(offset, jpeg.size, null)
            offset += padded(jpeg.size)
            """{"bufferView":$index,"mimeType":"image/jpeg"}"""
        }

        val accessors = mutableListOf(
            """{"bufferView":0,"componentType":5126,"count":$n,"type":"VEC3","min":[${min.joinToString(",")}],"max":[${max.joinToString(",")}]}""",
            """{"bufferView":1,"componentType":5126,"count":$n,"type":"VEC3"}""",
            """{"bufferView":2,"componentType":5126,"count":$n,"type":"VEC3"}""",
            """{"bufferView":3,"componentType":5126,"count":$n,"type":"VEC2"}""",
        )
        val plain = """{"doubleSided":true,"pbrMetallicRoughness":{"metallicFactor":0,"roughnessFactor":1}}"""
        val materials = mutableListOf(plain)
        for (i in pages.indices) materials.add(
            """{"doubleSided":true,"pbrMetallicRoughness":{"baseColorTexture":{"index":$i},"metallicFactor":0,"roughnessFactor":1}}"""
        )
        val primitives = mesh.groups.filter { it.count > 0 }.map { g ->
            accessors.add("""{"bufferView":4,"byteOffset":${g.start * 4},"componentType":5125,"count":${g.count},"type":"SCALAR"}""")
            // цвет вершин умножался бы на текстуру, поэтому он только там, где текстуры нет
            val color = if (g.page < 0) """"COLOR_0":2""" else """"TEXCOORD_0":3"""
            """{"attributes":{"POSITION":0,"NORMAL":1,$color},"indices":${accessors.size - 1},"material":${g.page + 1}}"""
        }
        val texturing = if (pages.isEmpty()) "" else
            """"images":[${images.joinToString(",")}],"samplers":[{"wrapS":33071,"wrapT":33071}],
"textures":[${pages.indices.joinToString(",") { """{"source":$it,"sampler":0}""" }}],"""
        val json = """{"asset":{"version":"2.0","generator":"Room Scan"},
"scene":0,"scenes":[{"nodes":[0]}],"nodes":[{"mesh":0,"name":"Scan"}],
"meshes":[{"primitives":[${primitives.joinToString(",")}]}],
"materials":[${materials.joinToString(",")}],$texturing
"buffers":[{"byteLength":$binSize}],
"bufferViews":[${views.joinToString(",")}],
"accessors":[${accessors.joinToString(",")}]}""".toByteArray()

        val jsonPadded = padded(json.size)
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

    private fun padded(size: Int) = (size + 3) / 4 * 4
}
