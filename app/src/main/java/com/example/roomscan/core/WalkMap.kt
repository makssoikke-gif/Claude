package com.example.roomscan.core

import kotlin.math.floor

/** Плоская карта препятствий для прогулки: всё, что стоит от колена до головы. */
class WalkMap(mesh: Mesh, private val cell: Float = 0.1f) {
    private val occupied: Set<Long>

    init {
        val count = HashMap<Long, Int>()
        for (v in 0 until mesh.vertexCount) {
            val height = mesh.positions[v * 3 + 1] - mesh.floorY
            if (height < 0.4f || height > 1.6f) continue
            count.merge(key(mesh.positions[v * 3], mesh.positions[v * 3 + 2]), 1, Int::plus)
        }
        occupied = count.filterValues { it >= 6 }.keys
    }

    private fun key(x: Float, z: Float) =
        (floor(x / cell).toInt().toLong() shl 32) or (floor(z / cell).toInt().toLong() and 0xffffffffL)

    fun blocked(x: Float, z: Float) = key(x, z) in occupied

    /** Новое положение после шага; вдоль стены скользим. Из занятой клетки выйти можно всегда. */
    fun move(x: Float, z: Float, dx: Float, dz: Float): Pair<Float, Float> {
        if (blocked(x, z)) return x + dx to z + dz
        val nx = if (blocked(x + dx, z)) x else x + dx
        val nz = if (blocked(nx, z + dz)) z else z + dz
        return nx to nz
    }
}
