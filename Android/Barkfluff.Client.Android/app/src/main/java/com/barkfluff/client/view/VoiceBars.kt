package com.barkfluff.client.view

import kotlin.math.max

/** Full heights in pixels. Immutable until the samples or the available width change. */
internal fun voiceBarHeights(width: Int, density: Float, samples: FloatArray): FloatArray {
    val count = ((width + density) / (3f * density)).toInt().coerceAtLeast(1)
    return FloatArray(count) { index ->
        val start = index * samples.size / count
        val end = max(start + 1, (index + 1) * samples.size / count)
        var peak = 0f
        for (i in start until end) peak = max(peak, samples[i])
        density * (2f + 14f * peak.coerceAtMost(1f))
    }
}

internal const val VOICE_REVEAL_MS = 725L

internal fun voiceBarScale(elapsed: Long, index: Int, count: Int): Float {
    val time = (elapsed - 125L) / 600f
    val delay = 0.4f * index / max(1, count - 1)
    val left = 1f - ((time - delay) / 0.6f).coerceIn(0f, 1f)
    return 1f - left * left * left * left * left
}
