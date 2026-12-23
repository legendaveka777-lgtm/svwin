package su.svwin.ui.servers

import kotlin.math.ln
import kotlin.math.roundToInt

/** Coarse quality bucket of a [ServerRating]; [UNKNOWN] means «not measured». */
enum class ServerGrade { EXCELLENT, GOOD, FAIR, POOR, UNKNOWN }

/**
 * Rating of one server: [score] is 0..100 (`null` when nothing was measured),
 * [grade] is its band, [confidence] is the number of usable measurements
 * behind it, and [rttMs]/[jitterMs]/[mbps] keep the raw inputs.
 *
 * The factory functions live in the [Companion]: a top-level `object` with the
 * same name as the class is not legal Kotlin, so `ServerRating.compute(...)`
 * resolves through the companion while `ServerRating` stays a type.
 */
data class ServerRating(
    val score: Int?,
    val grade: ServerGrade,
    val confidence: Int,
    val rttMs: Long?,
    val jitterMs: Long?,
    val mbps: Double?,
) {
    /** True when a score could be computed. */
    val measured: Boolean get() = score != null

    /** A score from a single sample (shown with «≈»). */
    val provisional: Boolean get() = score != null && confidence < 2

    companion object {
        /** Anchor points of the latency curve: RTT (ms) to score. */
        private val LATENCY_POINTS = listOf(
            30L to 100,
            60L to 90,
            100L to 80,
            150L to 70,
            250L to 55,
            400L to 40,
            700L to 20,
            1000L to 0,
        )

        /** Mbps at which [speedScore] reaches 100: `ln(1 + 100/2) == ln(51)`. */
        private const val SPEED_CEILING_MBPS = 100.0
        private val SPEED_SCALE = ln(1.0 + SPEED_CEILING_MBPS / 2.0)

        /** Cap of the jitter penalty: a very unstable server loses 20 points, no more. */
        private const val MAX_STABILITY_PENALTY = 20

        /**
         * Latency score, piecewise linear through [LATENCY_POINTS] and clamped
         * to 0..100: 30 ms and below is 100, 1000 ms and above is 0.
         * Null or negative RTT means «no answer» and scores nothing.
         */
        fun latencyScore(rttMs: Long?): Int? {
            if (rttMs == null || rttMs < 0) return null
            val first = LATENCY_POINTS.first()
            if (rttMs <= first.first) return first.second
            val last = LATENCY_POINTS.last()
            if (rttMs >= last.first) return last.second
            for (index in 1 until LATENCY_POINTS.size) {
                val (x1, y1) = LATENCY_POINTS[index - 1]
                val (x2, y2) = LATENCY_POINTS[index]
                if (rttMs <= x2) {
                    val t = (rttMs - x1).toDouble() / (x2 - x1)
                    return (y1 + t * (y2 - y1)).roundToInt().coerceIn(0, 100)
                }
            }
            return last.second
        }

        /**
         * Throughput score `round(100 * ln(1 + mbps/2) / ln(51))`, clamped to
         * 0..100, so 100 Mbps is full marks. Null, negative or non-finite
         * speeds score nothing.
         */
        fun speedScore(mbps: Double?): Int? {
            if (mbps == null || !mbps.isFinite() || mbps < 0) return null
            return (100.0 * ln(1.0 + mbps / 2.0) / SPEED_SCALE).roundToInt().coerceIn(0, 100)
        }

        /** Jitter penalty: one point per 10 ms, at most [MAX_STABILITY_PENALTY]. */
        fun stabilityPenalty(jitterMs: Long?): Int {
            if (jitterMs == null || jitterMs <= 0) return 0
            return minOf(MAX_STABILITY_PENALTY.toLong(), jitterMs / 10).toInt()
        }

        /** Band of [score]: >=80 EXCELLENT, >=60 GOOD, >=40 FAIR, else POOR; null UNKNOWN. */
        fun grade(score: Int?): ServerGrade = when {
            score == null -> ServerGrade.UNKNOWN
            score >= 80 -> ServerGrade.EXCELLENT
            score >= 60 -> ServerGrade.GOOD
            score >= 40 -> ServerGrade.FAIR
            else -> ServerGrade.POOR
        }

        /**
         * Rating of a ping [state]; [mbps] is the speed measured for it, if any.
         * Only [PingState.Ok] has data: jitter is the spread of its TCP samples
         * and confidence is their count (1 when the answer carried none).
         */
        fun compute(state: PingState?, mbps: Double? = null): ServerRating {
            if (state !is PingState.Ok) {
                return ServerRating(null, ServerGrade.UNKNOWN, 0, null, null, null)
            }
            val samples = state.tcpSamples
            val jitter = if (samples.size >= 2) samples.max() - samples.min() else null
            return compute(
                rttMs = state.rttMs,
                mbps = mbps,
                jitterMs = jitter,
                samples = samples.size.coerceAtLeast(1),
            )
        }

        /**
         * Rating from raw inputs: `round(0.6*latency + 0.4*speed - penalty)`
         * when a speed is known, `round(latency - penalty)` otherwise, clamped
         * to 0..100.
         */
        fun compute(rttMs: Long?, mbps: Double?, jitterMs: Long?, samples: Int): ServerRating {
            val latency = latencyScore(rttMs)
            val speed = speedScore(mbps)
            val penalty = stabilityPenalty(jitterMs)
            val score = latency?.let { lat ->
                val raw = if (speed == null) {
                    lat.toDouble() - penalty
                } else {
                    0.6 * lat + 0.4 * speed - penalty
                }
                raw.roundToInt().coerceIn(0, 100)
            }
            return ServerRating(
                score = score,
                grade = grade(score),
                confidence = samples.coerceAtLeast(0),
                rttMs = rttMs,
                jitterMs = jitterMs,
                mbps = mbps,
            )
        }

        /**
         * Ranking comparator: a real answer before a TCP-only one, a measured
         * server before an unknown one, a higher score, a lower RTT, a lower
         * index. Negative means the `A` server ranks first.
         */
        fun compareForRanking(
            scoreA: Int?, realA: Boolean, rttA: Long?, indexA: Int,
            scoreB: Int?, realB: Boolean, rttB: Long?, indexB: Int,
        ): Int {
            if (realA != realB) return if (realA) -1 else 1
            if ((scoreA != null) != (scoreB != null)) return if (scoreA != null) -1 else 1
            if (scoreA != null && scoreB != null && scoreA != scoreB) return scoreB.compareTo(scoreA)
            if (rttA != rttB) {
                if (rttA == null) return 1
                if (rttB == null) return -1
                return rttA.compareTo(rttB)
            }
            return indexA.compareTo(indexB)
        }
    }
}
