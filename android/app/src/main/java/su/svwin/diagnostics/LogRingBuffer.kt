package su.svwin.diagnostics

import java.util.ArrayDeque

/**
 * Bounded FIFO of log lines: once [capacity] lines or [budgetBytes] bytes are
 * reached the oldest line is dropped, so memory use stays constant on a
 * long-running process (§5.4: the device-side log
 * buffer is diagnostics only and never leaves the device on its own).
 *
 * The byte budget and line truncation mirror the Rust ring buffer in
 * `crates/svwin-jni/src/diagnostics.rs`.
 *
 * Thread-safe: [add] and the readers synchronize on the instance.
 */
class LogRingBuffer(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val budgetBytes: Int = DEFAULT_BUDGET_BYTES,
) {

    private val lines = ArrayDeque<String>()
    private var bytes = 0

    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
        require(budgetBytes > 0) { "budget must be positive, was $budgetBytes" }
    }

    /**
     * Appends [line], evicting the oldest entries when the line count or the
     * byte budget is exceeded. Line breaks are stripped and lines longer than
     * [MAX_LINE_BYTES] (plus the `…` marker) are truncated.
     */
    fun add(line: String) {
        val limit = minOf(MAX_LINE_BYTES, budgetBytes - 1)
        val stored = truncate(line, limit)
        if (stored.isEmpty()) return
        val storedBytes = stored.utf8Size() + 1 // the joining newline
        synchronized(this) {
            while (lines.isNotEmpty() &&
                (lines.size >= capacity || bytes + storedBytes > budgetBytes)
            ) {
                bytes -= lines.removeFirst().utf8Size() + 1
            }
            lines.addLast(stored)
            bytes += storedBytes
        }
    }

    /** Lines in insertion order, oldest first. */
    fun snapshot(): List<String> = synchronized(this) { lines.toList() }

    fun size(): Int = synchronized(this) { lines.size }

    /** Approximate size of the stored lines in bytes, including separators. */
    fun bytes(): Int = synchronized(this) { bytes }

    fun clear() {
        synchronized(this) {
            lines.clear()
            bytes = 0
        }
    }

    private fun truncate(line: String, maxBytes: Int): String {
        val flat = line.filter { it != '\n' && it != '\r' }
        if (flat.utf8Size() <= maxBytes) return flat
        val out = StringBuilder()
        var used = 0
        var index = 0
        while (index < flat.length) {
            val codePoint = flat.codePointAt(index)
            val chars = Character.charCount(codePoint)
            val piece = flat.substring(index, index + chars)
            val pieceBytes = piece.utf8Size()
            if (used + pieceBytes > maxBytes) break
            out.append(piece)
            used += pieceBytes
            index += chars
        }
        out.append('…')
        return out.toString()
    }

    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

    companion object {
        /** Android events kept for a report; the Rust side keeps 10 000. */
        const val DEFAULT_CAPACITY = 2_000
        /** Byte budget, matching the Rust ring buffer (≤ 1 MiB per §5.4). */
        const val DEFAULT_BUDGET_BYTES = 1024 * 1024
        /** Maximum line length in bytes before the `…` marker (as in Rust). */
        const val MAX_LINE_BYTES = 4096
    }
}
