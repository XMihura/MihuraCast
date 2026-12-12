package dev.luma.cast.network

/** Inclusive HTTP range over a non-empty resource. Null denotes an invalid or unsatisfiable request. */
fun byteRange(header: String, size: Long): LongRange? {
    if (size <= 0) return null
    val match = RANGE.matchEntire(header.trim()) ?: return null
    val (from, to) = match.destructured
    if (from.isEmpty()) {
        val suffix = to.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return (size - suffix).coerceAtLeast(0)..<size
    }
    val first = from.toLongOrNull() ?: return null
    val last = if (to.isEmpty()) size - 1 else to.toLongOrNull() ?: return null
    if (first >= size || last < first) return null
    return first..minOf(last, size - 1)
}

private val RANGE = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)
