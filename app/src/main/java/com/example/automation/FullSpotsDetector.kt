package com.example.automation

import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Détecte le signal "Toutes les places sont prises" affiché après un clic sur Cible 1 :
 * 1. Via l'arbre d'accessibilité / les Toasts / les fenêtres système (Android 8+).
 * 2. Via OCR hors-ligne ML Kit sur la capture d'écran (Android 11+) si le message
 *    est affiché dans une vue personnalisée, WebView ou bannière graphique.
 */
object FullSpotsDetector {

    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun matchesText(raw: CharSequence?): Boolean {
        if (raw.isNullOrBlank()) return false
        val normalized = normalize(raw.toString())
        if (normalized.isEmpty()) return false
        return normalized.contains("toutes les places sont prise") ||
            normalized.contains("places sont prise") ||
            (normalized.contains("toutes les places") && normalized.contains("prise")) ||
            normalized.contains("plus de places disponible") ||
            normalized.contains("aucune place disponible")
    }

    fun scanWindows(
        roots: List<AccessibilityNodeInfo?>,
        ownPackageName: String
    ): Boolean {
        for (root in roots) {
            if (root == null) continue
            val pkg = root.packageName?.toString()
            if (pkg == ownPackageName) continue
            if (scanNodeTree(root, depth = 0)) {
                return true
            }
        }
        return false
    }

    private fun scanNodeTree(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 28) return false
        if (matchesText(node.text) || matchesText(node.contentDescription)) {
            return true
        }
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            val found = scanNodeTree(child, depth + 1)
            @Suppress("DEPRECATION")
            runCatching { child.recycle() }
            if (found) return true
        }
        return false
    }

    suspend fun scanBitmapWithOcr(bitmap: Bitmap): Boolean {
        return withTimeoutOrNull(1400L) {
            suspendCancellableCoroutine { continuation ->
                val image = InputImage.fromBitmap(bitmap, 0)
                textRecognizer.process(image)
                    .addOnSuccessListener { result ->
                        val found = matchesText(result.text)
                        if (continuation.isActive) {
                            continuation.resume(found)
                        }
                    }
                    .addOnFailureListener {
                        if (continuation.isActive) {
                            continuation.resume(false)
                        }
                    }
                    .addOnCanceledListener {
                        if (continuation.isActive) {
                            continuation.resume(false)
                        }
                    }
            }
        } ?: false
    }

    private fun normalize(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        val noDiacritics = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                noDiacritics.append(ch)
            }
        }
        return noDiacritics.toString()
            .lowercase(Locale.FRANCE)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }
}
