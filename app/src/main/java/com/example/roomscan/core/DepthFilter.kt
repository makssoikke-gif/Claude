package com.example.roomscan.core

import kotlin.math.abs

/** Чистка карты глубины до того, как она попадёт в объём. */
object DepthFilter {
    /**
     * «Летающие» пиксели: значение оторвано от соседей - на краях предметов и в шуме.
     * Пиксель остаётся, если хотя бы треть его измеренных соседей на близкой глубине.
     */
    fun removeFlying(frame: DepthFrame): DepthFrame {
        val w = frame.width
        val h = frame.height
        val confidence = frame.confidence.copyOf()
        for (v in 0 until h) for (u in 0 until w) {
            val i = v * w + u
            if (frame.confidence[i].toInt() == 0) continue
            val z = frame.depthMm[i].toInt() and 0xffff
            var measured = 0
            var close = 0
            for (y in maxOf(0, v - 1)..minOf(h - 1, v + 1)) for (x in maxOf(0, u - 1)..minOf(w - 1, u + 1)) {
                val j = y * w + x
                if (j == i || (frame.confidence[j].toInt() and 255) < Volume.MIN_CONFIDENCE) continue
                measured++
                if (abs((frame.depthMm[j].toInt() and 0xffff) - z) < z * 0.07f) close++
            }
            // одинокий пиксель не с чем сравнить - его тоже не берём
            if (measured < 2 || close * 3 < measured) confidence[i] = 0
        }
        return DepthFrame(
            w, h, frame.depthMm, confidence, frame.fx, frame.fy, frame.cx, frame.cy,
            frame.pose, frame.color, frame.colorWidth, frame.colorHeight,
        )
    }
}
