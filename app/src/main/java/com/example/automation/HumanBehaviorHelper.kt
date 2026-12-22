package com.example.automation

import android.graphics.Path
import kotlin.random.Random

/**
 * Paramètres organiques de temporisation et de gestes tactiles pour imiter
 * un comportement humain réel sur Instagram et TikTok et limiter les risques de blocage.
 */
object HumanBehaviorHelper {

    data class HumanTapSpec(
        val path: Path,
        val durationMs: Long
    )

    data class HumanSwipeSpec(
        val path: Path,
        val durationMs: Long
    )

    fun buildHumanTap(
        x: Float,
        y: Float,
        screenW: Int,
        screenH: Int,
        maxJitterPx: Float = 6.5f
    ): HumanTapSpec {
        val minX = 14f
        val maxX = (screenW - 14).toFloat().coerceAtLeast(minX + 4f)
        val minY = 14f
        val maxY = (screenH - 14).toFloat().coerceAtLeast(minY + 4f)

        // Légère dispersion centrée (somme de deux uniformes => distribution triangulaire)
        val jitterX = ((Random.nextFloat() - Random.nextFloat()) * maxJitterPx)
        val jitterY = ((Random.nextFloat() - Random.nextFloat()) * maxJitterPx)

        val startX = (x + jitterX).coerceIn(minX, maxX)
        val startY = (y + jitterY).coerceIn(minY, maxY)
        val microDriftX = (Random.nextFloat() - 0.5f) * 3.0f
        val microDriftY = (Random.nextFloat() - 0.5f) * 3.0f
        val endX = (startX + microDriftX).coerceIn(minX, maxX)
        val endY = (startY + microDriftY).coerceIn(minY, maxY)

        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val durationMs = Random.nextLong(68L, 142L)
        return HumanTapSpec(path = path, durationMs = durationMs)
    }

    fun buildHumanSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        baseDurationMs: Long = 310L,
        screenW: Int,
        screenH: Int
    ): HumanSwipeSpec {
        val minX = 24f
        val maxX = (screenW - 24).toFloat().coerceAtLeast(minX + 8f)
        val minY = 24f
        val maxY = (screenH - 24).toFloat().coerceAtLeast(minY + 8f)

        val sx = (startX + (Random.nextFloat() - 0.5f) * 26f).coerceIn(minX, maxX)
        val sy = (startY + (Random.nextFloat() - 0.5f) * 20f).coerceIn(minY, maxY)
        val ex = (endX + (Random.nextFloat() - 0.5f) * 34f).coerceIn(minX, maxX)
        val ey = (endY + (Random.nextFloat() - 0.5f) * 20f).coerceIn(minY, maxY)

        val midX = ((sx + ex) * 0.5f + (Random.nextFloat() - 0.5f) * 30f).coerceIn(minX, maxX)
        val midY = ((sy + ey) * 0.5f + (Random.nextFloat() - 0.5f) * 18f).coerceIn(minY, maxY)

        val path = Path().apply {
            moveTo(sx, sy)
            quadTo(midX, midY, ex, ey)
        }
        val durationMs = (baseDurationMs + Random.nextLong(-55L, 115L)).coerceIn(220L, 480L)
        return HumanSwipeSpec(path = path, durationMs = durationMs)
    }

    fun socialLaunchSettleDelayMs(): Long = Random.nextLong(1_150L, 2_250L)

    fun preFollowObservationDelayMs(): Long = Random.nextLong(1_200L, 2_600L)

    fun preLikeWatchDelayMs(): Long = Random.nextLong(2_100L, 3_900L)

    fun postActionDwellDelayMs(isLikeTask: Boolean): Long = if (isLikeTask) {
        Random.nextLong(1_500L, 3_000L)
    } else {
        Random.nextLong(1_300L, 2_700L)
    }

    fun shouldBrowseFeedAfterAction(): Boolean = Random.nextFloat() < 0.45f

    fun postBrowsePauseDelayMs(): Long = Random.nextLong(850L, 1_750L)

    fun interTaskPauseSeconds(minConfiguredSeconds: Int): Int {
        val base = maxOf(minConfiguredSeconds, 4)
        return (base + Random.nextInt(1, 7)).coerceIn(4, 24)
    }

    fun nextMicroBreakThreshold(): Int = Random.nextInt(7, 12)

    fun microBreakSeconds(): Int = Random.nextInt(16, 33)

    fun rateLimitCooldownMs(): Long = Random.nextLong(210_000L, 390_000L)
}
