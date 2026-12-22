package com.example.automation

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Détecte autour de la position de la Cible 1 la présence d'un bouton circulaire
 * orange vif contenant une icône blanche (ex. cœur blanc sur fond orange).
 */
object OrangeButtonDetector {

    fun hasOrangeWhiteButton(
        bitmap: Bitmap,
        centerX: Int,
        centerY: Int,
        density: Float
    ): Boolean {
        val radiusPx = (38f * density).toInt().coerceIn(40, 200)
        val left = (centerX - radiusPx).coerceIn(0, bitmap.width - 1)
        val right = (centerX + radiusPx).coerceIn(left + 1, bitmap.width)
        val top = (centerY - radiusPx).coerceIn(0, bitmap.height - 1)
        val bottom = (centerY + radiusPx).coerceIn(top + 1, bitmap.height)

        val patchW = right - left
        val patchH = bottom - top
        if (patchW < 12 || patchH < 12) return false

        val step = max(2, min(patchW, patchH) / 28)
        val hsv = FloatArray(3)

        var totalSamples = 0
        var orangeSamples = 0
        var minOx = Int.MAX_VALUE
        var maxOx = Int.MIN_VALUE
        var minOy = Int.MAX_VALUE
        var maxOy = Int.MIN_VALUE

        for (y in top until bottom step step) {
            for (x in left until right step step) {
                totalSamples += 1
                val pixel = bitmap.getPixel(x, y)
                if (isVividOrange(pixel, hsv)) {
                    orangeSamples += 1
                    if (x < minOx) minOx = x
                    if (x > maxOx) maxOx = x
                    if (y < minOy) minOy = y
                    if (y > maxOy) maxOy = y
                }
            }
        }

        if (totalSamples == 0 || orangeSamples < 16) return false
        val orangeRatio = orangeSamples.toFloat() / totalSamples.toFloat()
        if (orangeRatio < 0.08f) return false

        // Vérifier que le bouton orange forme une zone compacte et contient du blanc au centre
        val orangeBoxW = maxOx - minOx
        val orangeBoxH = maxOy - minOy
        if (orangeBoxW < (18f * density).toInt() || orangeBoxH < (18f * density).toInt()) {
            return false
        }

        val insetX = (orangeBoxW * 0.12f).toInt()
        val insetY = (orangeBoxH * 0.12f).toInt()
        val innerLeft = (minOx + insetX).coerceAtLeast(left)
        val innerRight = (maxOx - insetX).coerceAtMost(right - 1)
        val innerTop = (minOy + insetY).coerceAtLeast(top)
        val innerBottom = (maxOy - insetY).coerceAtMost(bottom - 1)
        if (innerRight <= innerLeft || innerBottom <= innerTop) return false

        var innerSamples = 0
        var whiteInsideOrange = 0
        for (y in innerTop..innerBottom step step) {
            for (x in innerLeft..innerRight step step) {
                innerSamples += 1
                val pixel = bitmap.getPixel(x, y)
                if (isCleanWhite(pixel)) {
                    whiteInsideOrange += 1
                }
            }
        }

        if (innerSamples == 0 || whiteInsideOrange < 6) return false
        val whiteRatioInBox = whiteInsideOrange.toFloat() / innerSamples.toFloat()
        // Le cœur/symbole blanc occupe typiquement 5 % à 55 % de l'intérieur du cercle orange
        return whiteRatioInBox in 0.04f..0.60f
    }

    private fun isVividOrange(pixel: Int, hsv: FloatArray): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        if (r < 155 || r - g < 35 || g - b < 20) return false

        Color.RGBToHSV(r, g, b, hsv)
        val hue = hsv[0]
        val sat = hsv[1]
        val value = hsv[2]
        return hue in 12f..44f && sat >= 0.50f && value >= 0.55f
    }

    private fun isCleanWhite(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        if (r < 198 || g < 198 || b < 198) return false
        val spread = max(r, max(g, b)) - min(r, min(g, b))
        return spread <= 48
    }

    /**
     * Détecte visuellement le bouton bleu vif "Suivre" / "Follow" dans l'en-tête d'un profil Instagram
     * (pleine largeur ou moitié gauche à côté de "Envoyer un message") et retourne ses coordonnées
     * normalisées (0f..1f) exactes, ou null s'il n'est pas visible.
     */
    fun findBlueFollowButtonCenter(
        bitmap: Bitmap,
        minYNormalized: Float = 0.14f,
        maxYNormalized: Float = 0.68f
    ): Pair<Float, Float>? {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 120 || h < 200) return null

        val minY = (h * minYNormalized).toInt().coerceIn(0, h - 2)
        val maxY = (h * maxYNormalized).toInt().coerceIn(minY + 1, h)
        val step = max(2, w / 180)
        val maxTextGapPx = max(step * 3, w / 55)
        val minSpanPx = (w * 0.25f).toInt()
        val maxSpanPx = (w * 0.96f).toInt()
        val minBarHeightPx = (h * 0.020f).toInt().coerceAtLeast(step * 3)
        val maxBarHeightPx = (h * 0.115f).toInt()
        val hsv = FloatArray(3)

        data class RowSpan(val y: Int, val startX: Int, val endX: Int)
        val matchingRows = ArrayList<RowSpan>(32)

        for (y in minY until maxY step step) {
            var curStart = -1
            var lastBlueX = -1
            var blueInSpan = 0
            var samplesInSpan = 0
            var bestSpanW = 0
            var bestStart = 0
            var bestEnd = 0

            for (x in 0 until w step step) {
                val pixel = bitmap.getPixel(x, y)
                val isBlue = isInstagramBlue(pixel, hsv)
                if (isBlue) {
                    if (curStart < 0) {
                        curStart = x
                        blueInSpan = 1
                        samplesInSpan = 1
                    } else {
                        val gap = x - lastBlueX
                        val skippedSteps = ((gap - step) / step).coerceAtLeast(0)
                        samplesInSpan += 1 + skippedSteps
                        blueInSpan += 1
                    }
                    lastBlueX = x
                } else if (curStart >= 0 && (x - lastBlueX) > maxTextGapPx) {
                    val spanW = lastBlueX - curStart
                    if (spanW >= minSpanPx &&
                        spanW <= maxSpanPx &&
                        samplesInSpan > 0 &&
                        (blueInSpan.toFloat() / samplesInSpan.toFloat()) >= 0.48f &&
                        spanW > bestSpanW
                    ) {
                        bestSpanW = spanW
                        bestStart = curStart
                        bestEnd = lastBlueX
                    }
                    curStart = -1
                    lastBlueX = -1
                    blueInSpan = 0
                    samplesInSpan = 0
                }
            }
            if (curStart >= 0) {
                val spanW = lastBlueX - curStart
                if (spanW >= minSpanPx &&
                    spanW <= maxSpanPx &&
                    samplesInSpan > 0 &&
                    (blueInSpan.toFloat() / samplesInSpan.toFloat()) >= 0.48f &&
                    spanW > bestSpanW
                ) {
                    bestSpanW = spanW
                    bestStart = curStart
                    bestEnd = lastBlueX
                }
            }
            if (bestSpanW > 0) {
                matchingRows.add(RowSpan(y, bestStart, bestEnd))
            }
        }

        if (matchingRows.isEmpty()) return null

        val bands = ArrayList<MutableList<RowSpan>>()
        for (row in matchingRows) {
            val lastBand = bands.lastOrNull()
            if (lastBand != null) {
                val prev = lastBand.last()
                val sameYBand = (row.y - prev.y) <= (step * 2)
                val similarLeft = kotlin.math.abs(row.startX - prev.startX) <= (w * 0.08f)
                val similarRight = kotlin.math.abs(row.endX - prev.endX) <= (w * 0.08f)
                if (sameYBand && similarLeft && similarRight) {
                    lastBand.add(row)
                    continue
                }
            }
            bands.add(mutableListOf(row))
        }

        val validBand = bands.firstOrNull { band ->
            val topY = band.first().y
            val botY = band.last().y
            val bandH = botY - topY + step
            band.size >= 3 && bandH in minBarHeightPx..maxBarHeightPx
        } ?: return null

        val sortedStarts = validBand.map { it.startX }.sorted()
        val sortedEnds = validBand.map { it.endX }.sorted()
        val medStart = sortedStarts[sortedStarts.size / 2]
        val medEnd = sortedEnds[sortedEnds.size / 2]
        val centerX = (medStart + medEnd) / 2f
        val centerY = (validBand.first().y + validBand.last().y) / 2f

        val normX = (centerX / w.toFloat()).coerceIn(0.05f, 0.95f)
        val normY = (centerY / h.toFloat()).coerceIn(0.10f, 0.72f)
        return normX to normY
    }

    private fun isInstagramBlue(pixel: Int, hsv: FloatArray): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        if (b < 165 || (b - r) < 45 || (b - g) < 22) return false

        Color.RGBToHSV(r, g, b, hsv)
        val hue = hsv[0]
        val sat = hsv[1]
        val value = hsv[2]
        return hue in 192f..252f && sat >= 0.42f && value >= 0.55f
    }
}
