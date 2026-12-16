package io.github.xororz.localdream.service

/** A missing size makes the whole total unknown. Never divide a package by a single part. */
internal object DownloadMeter {
    fun total(sizes: Collection<Long>): Long =
        if (sizes.isEmpty() || sizes.any { it <= 0L }) -1L else sizes.sum()

    // Completion is signalled separately after verification and installation.
    fun fraction(done: Long, total: Long): Float =
        if (total <= 0L) 0f else (done.toDouble() / total).coerceIn(0.0, 0.9999).toFloat()
}
