package com.example.automation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Cerveau autonome lisant silencieusement l'écran (image + éléments d'accessibilité)
 * via Firebase AI Logic (Gemini 4 Hydrogen / Gemini 3.5 Flash-Lite) pour déduire
 * l'action exacte à exécuter selon les indications et instructions affichées.
 */
object ScreenBrainAnalyzer {

    private const val TAG = "ScreenBrainAnalyzer"
    private const val MODEL_NAME = "gemini-4-hydrogen"
    private const val FALLBACK_MODEL_NAME = "gemini-3.5-flash-lite"
    private const val PRIMARY_TIMEOUT_MS = 25_000L
    private const val FALLBACK_TIMEOUT_MS = 35_000L
    private const val PRIMARY_COOLDOWN_MS = 90_000L
    private const val MAX_ELEMENTS = 360
    private const val MAX_TEXT_LINES = 380
    private const val MAX_IMAGE_WIDTH = 720

    private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
    private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")

    @Volatile
    private var primaryCooldownUntilMs: Long = 0L

    enum class RobotDecisionAction {
        TAP,
        CLOSE_SOCIAL_RETURN_BROWSER,
        SCREENSHOT,
        SWIPE_UP,
        SWIPE_DOWN,
        SWIPE_LEFT,
        SWIPE_RIGHT,
        OPEN_RECENTS,
        BACK,
        WAIT
    }

    data class UiTargetNode(
        val id: Int,
        val label: String,
        val centerX: Int,
        val centerY: Int,
        val width: Int,
        val height: Int,
        val clickable: Boolean,
        val hasOwnLabel: Boolean,
        val enabled: Boolean = true
    )

    data class ScreenObservation(
        val foregroundPackage: String?,
        val screenWidth: Int,
        val screenHeight: Int,
        val visibleTexts: List<String>,
        val interactiveNodes: List<UiTargetNode>,
        val screenshotBitmap: Bitmap?
    )

    data class RobotDecision(
        val situation: String,
        val action: RobotDecisionAction,
        val targetElementId: Int?,
        val xPermille: Int?,
        val yPermille: Int?,
        val waitSeconds: Int,
        val pausedPlatform: String? = null,
        val pauseSeconds: Int? = null
    )

    private val decisionSchema by lazy {
        Schema.obj(
            properties = mapOf(
                "situation" to Schema.string(
                    description = "Résumé très court (max 45 caractères, en français) de la situation ou instruction visible."
                ),
                "action" to Schema.enumeration(
                    values = listOf(
                        "TAP",
                        "CLOSE_SOCIAL_RETURN_BROWSER",
                        "SCREENSHOT",
                        "SWIPE_UP",
                        "SWIPE_DOWN",
                        "SWIPE_LEFT",
                        "SWIPE_RIGHT",
                        "OPEN_RECENTS",
                        "BACK",
                        "WAIT"
                    ),
                    description = "Prochaine action à exécuter immédiatement."
                ),
                "targetElementId" to Schema.integer(
                    description = "ID numérique de l'élément cliquable [id] si action=TAP.",
                    nullable = true
                ),
                "xPermille" to Schema.integer(
                    description = "Position horizontale normalisée 0..1000 si aucun targetElementId ne correspond.",
                    nullable = true
                ),
                "yPermille" to Schema.integer(
                    description = "Position verticale normalisée 0..1000 si aucun targetElementId ne correspond.",
                    nullable = true
                ),
                "waitSeconds" to Schema.integer(
                    description = "Secondes d'attente après cette action (0 à 15)."
                ),
                "pausedPlatform" to Schema.enumeration(
                    values = listOf("NONE", "INSTAGRAM", "TIKTOK"),
                    description = "Indique si Instagram ou TikTok affiche une pause, un blocage temporaire, un quota atteint ou aucune tâche disponible.",
                    nullable = true
                ),
                "pauseSeconds" to Schema.integer(
                    description = "Durée estimée de la pause en secondes (30 à 900) si pausedPlatform != NONE.",
                    nullable = true
                )
            ),
            optionalProperties = listOf("targetElementId", "xPermille", "yPermille", "pausedPlatform", "pauseSeconds")
        )
    }

    private val primaryModel by lazy {
        // gemini-4-hydrogen defaults to HIGH and rejects MINIMAL with HTTP 400; LOW minimizes latency safely.
        createModel(MODEL_NAME, ThinkingLevel.LOW)
    }
    private val fallbackModel by lazy {
        createModel(FALLBACK_MODEL_NAME, ThinkingLevel.MINIMAL)
    }

    private fun createModel(modelName: String, level: ThinkingLevel) =
        Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = decisionSchema
                maxOutputTokens = 4096
                temperature = 0.1f
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            },
            systemInstruction = content {
                text(
                    """
                    Tu es un robot d'automatisation Android autonome, intelligent et silencieux.
                    À chaque observation de l'écran (capture + textes + éléments cliquables + état de progression), tu lis attentivement les instructions et messages affichés et tu choisis UNE seule prochaine action logique.

                    RÈGLES POUR LE CYCLE DES TÂCHES (Chrome pr.social ↔ Instagram / TikTok ↔ Galerie Photo Picker) :
                    1. NAVIGATION & SÉLECTION DES TÂCHES :
                       - ÉTAPE DASHBOARD ("Accueil" / "Solde" / "Trouver des tâches") : clique sur "Tâches" dans la barre de navigation tout en bas (Accueil | Tâches | Mes tâches | Portefeuille | Plus).
                       - ÉTAPE RÉSEAU : sur la page Tâches, l'onglet "Tous" ("Tous les réseaux") permet de faire À LA FOIS les tâches Instagram et TikTok (choisis indifféremment "Abonnement sur Instagram/TikTok" et "J'aime sur Instagram/TikTok", mais JAMAIS YouTube, Telegram, LinkedIn ou MAX). Tu peux aussi utiliser les onglets "Instagram" ou "TikTok" en haut si l'un des deux est en pause ou pour alterner entre les deux réseaux.
                       - ÉTAPE FILTRE "Type de tâche" : si le menu "Type de tâche" ("Tous les types", "Abonnements", "J'aime", "Commentaires") est ouvert, choisis "Abonnements" si "Abonnements uniquement = OUI", sinon choisis "Tous les types" (afin d'exécuter Abonnements ET J'aime).
                       - Si "Abonnements uniquement = OUI" : traite UNIQUEMENT "Abonnement sur ..." et annule/ferme toute tâche "J'aime".
                       - Si "Abonnements uniquement = NON" : traite TOUTES les tâches "Abonnement sur ..." ET "J'aime sur ..." (avec ou sans capture d'écran). Ne rejette JAMAIS les tâches "J'aime" !
                       - Ignore toujours les tâches "Commenter sur ..." / "Commentaire sur ..." / "Partager sur ..." et clique sur la première ligne "Abonnement sur ..." ou "J'aime sur ..." (si "Abonnements uniquement = NON"). Si aucune tâche valide n'est visible, fais SWIPE_UP.
                       - NE CLIQUE JAMAIS sur le bouton flottant vert '...' sur le bord de l'écran ni sur l'onglet '... +20'.
                    2. ÉTAPE 2 (Commencer) :
                       - Sur une fiche avant démarrage ("Commencer • $...") : clique sur le bouton orange "Commencer".
                    3. ÉTAPE 3 (Ouvrir le lien dans l'application sociale) :
                       - Sur une fiche "En cours" ("Ouvrez le profil...", "Ouvrez la publication...", "www.instagram...", "www.tiktok...", "vt.tiktok...") lorsque le lien n'a pas encore été ouvert :
                         clique sur l'URL ou l'icône flèche diagonale "↗" dans la barre du lien (JAMAIS l'icône copier à l'extrême droite, et PAS encore "Vérifier" ni "Ajouter une capture d'écran").
                         Donne waitSeconds = 5 pour laisser Instagram ou TikTok s'ouvrir.
                       - Si Chrome affiche "Ouvrir dans l'application" / "Utiliser l'application" / "Ouvrir", clique dessus.
                       - Si Android affiche "Ouvrir avec" ("Open with"), choisis Instagram ou TikTok selon la tâche puis "Une seule fois" / "Just once".
                    4. ÉTAPE 4 (Instagram ou TikTok — Profil ou Publication/Vidéo) :
                       - Si un popup bloque l'écran ("Plus tard", "Pas maintenant", "Not now", "Non merci", "Ignorer"), ferme-le en cliquant dessus.
                       - Si la page sociale est introuvable, cassée ou indisponible ("Cette page n'est pas disponible", "Utilisateur introuvable", "Vidéo indisponible", "Contenu indisponible") : choisis CLOSE_SOCIAL_RETURN_BROWSER pour revenir sur Chrome et annuler la tâche.
                       - CAS A — TÂCHE D'ABONNEMENT (profil Instagram ou TikTok) :
                         * Si la page charge encore (aucun profil ni bouton visible), fais WAIT (waitSeconds = 3).
                         * Regarde VISUELLEMENT la capture d'écran :
                           - Sur Instagram, le bouton "Suivre" (ou "Follow") est un bouton BLEU vif : parfois pleine largeur sous les stats, parfois uniquement sur la MOITIÉ GAUCHE à côté de "Envoyer un message" / "Contacter", et sa hauteur varie selon la bio/liens.
                           - Sur TikTok, le bouton "S'abonner" / "Suivre" / "Follow" est ROSE/ROUGE.
                           - NE CLIQUE JAMAIS sur "Envoyer un message", "Contacter", le compteur "suivi(e)s", ni sur "Suivi(e) par ...".
                           - Clique au centre exact du bouton coloré "Suivre" / "S'abonner" / "Follow". Si un précédent clic par ID a raté ou si aucun [id] ne correspond exactement au bouton coloré, fournis directement les coordonnées visuelles exactes (xPermille, yPermille) du centre du bouton BLEU/ROUGE dans l'image (targetElementId = null) !
                           - Tant que le bouton bleu "Suivre" (ou rouge "S'abonner") est encore présent, NE QUITTES PAS l'application sociale — reclique dessus !
                         * Dès que le profil affiche VISUELLEMENT le bouton gris "Suivi(e)", "Abonné", "Abonné(e)", "Amis", "Following", "Demandé" ou "Requested" :
                           - Si "Capture preuve requise = OUI" et capture pas encore prise : choisis SCREENSHOT !
                           - Sinon : choisis CLOSE_SOCIAL_RETURN_BROWSER.
                       - CAS B — TÂCHE J'AIME (vidéo TikTok ou publication Instagram) :
                         * Sur une vidéo TikTok : regarde la colonne d'icônes à droite. Il y a l'avatar du créateur avec un badge "+" (pour s'abonner) et juste en dessous le cœur blanc (pour aimer).
                           1) Si le badge "+" sur l'avatar est encore visible et pas encore cliqué, clique dessus (waitSeconds = 1).
                           2) Si le cœur est encore blanc/vide (non aimé), clique sur le cœur blanc (waitSeconds = 1).
                         * Sur une publication / Reel Instagram : clique sur le cœur blanc/contour ("J'aime" / "Like") pour l'aimer (et sur "Suivre" s'il est juste à côté si besoin).
                         * Dès que le cœur est rouge/rose (aimé) :
                           - Si "Capture preuve requise = OUI" et capture pas encore prise : choisis SCREENSHOT pour capturer la preuve proprement !
                           - Sinon : choisis CLOSE_SOCIAL_RETURN_BROWSER.
                    5. ÉTAPE 5 (De retour sur Chrome — Vérification ou Capture d'écran) :
                       - Si le bouton orange "Envoyer pour vérification" est affiché (capture déjà jointe) : clique UNIQUEMENT sur "Envoyer pour vérification" (waitSeconds = 4).
                       - Si "Capture preuve requise = OUI" et la capture vient d'être prise : clique sur le bouton orange en bas "Ajouter une capture d'écran" (JAMAIS le titre du cadre "Ajoutez une capture d'écran" plus haut, et JAMAIS "Changer" si une capture est déjà jointe).
                       - Si c'est une tâche sans capture et le retour d'Instagram/TikTok est fait : clique UNIQUEMENT sur "Vérifier mon abonnement" ou "Vérifier mon J'aime". INTERDICTION de recliquer sur le lien.
                    6. ÉTAPE 6 (Galerie / Photo Picker Android — après "Ajouter une capture d'écran") :
                       - Quand l'écran affiche la galerie ("Rechercher Google Photos", onglets "Photos" / "Collections", grille d'images) :
                         * Si le bouton "OK" (ou "Ajouter", "Terminé") est visible en bas à droite (photo sélectionnée) : clique sur "OK" (waitSeconds = 2).
                         * Sinon (aucune photo encore cochée) : clique sur la TOUTE PREMIÈRE photo tout en haut à gauche de la grille "Photos" (c'est toujours la capture d'écran la plus récente), avec waitSeconds = 1.
                    7. ÉTAPE 7 (Tâche suivante & Cas particuliers / Exceptions) :
                       - Quand "En vérification" et "Tâche suivante" sont affichés : clique sur "Tâche suivante" (JAMAIS "Ouvrir « Mes tâches »").
                       - IMPORTANT — "Vous avez déjà pris cette tâche" / "Vous la trouverez dans « Mes tâches »" : NE CLIQUE JAMAIS sur "Ouvrir « Mes tâches »" ! Ferme la fiche avec le bouton "X" en haut à droite de la fiche (ou BACK).
                       - Si Chrome est sur la page "Mes tâches" au lieu de la liste principale des tâches : clique sur "Tâches" dans la barre en bas ou en haut (ou fais BACK).
                       - Si "Toutes les places sont prises", "Tâche expirée", "Temps écoulé", "Cette tâche n'est plus disponible", "Vérification échouée" ou lien cassé : clique sur "Annuler la tâche", "Tâche suivante", "X" ou fais BACK.
                       - Si une fiche "Commenter sur...", "Commentaire sur..." ou "Partager sur..." non supportée est ouverte : clique sur "Annuler la tâche", "X" ou BACK.
                    8. PAUSE / LIMITE D'UNE PLATEFORME (Instagram ↔ TikTok) :
                       - Si Instagram OU TikTok affiche une pause temporaire, limite atteinte, "patientez", "réessayez plus tard", "trop vite" ou "0 tâche" :
                         renseigne pausedPlatform = "INSTAGRAM" ou "TIKTOK" (et pauseSeconds si un délai est visible, sinon 180).

                    RÈGLES GÉNÉRALES DES ACTIONS :
                    - TAP : privilégie targetElementId quand un élément [id] correspond clairement, sinon donne (xPermille, yPermille) entre 0 et 1000.
                    - CLOSE_SOCIAL_RETURN_BROWSER : ferme l'application sociale (Instagram/TikTok) et ramène Chrome au premier plan.
                    - SCREENSHOT : capture l'écran proprement dans la galerie quand la preuve est prête et requise.
                    - SWIPE_UP / SWIPE_DOWN / SWIPE_LEFT / SWIPE_RIGHT : pour faire défiler une liste ou vidéo.
                    - OPEN_RECENTS / BACK / WAIT : navigation ou attente de chargement.
                    Évite de répéter en boucle la même action si l'écran n'a pas changé : adapte ta stratégie (fermer X, BACK, annuler ou SWIPE_UP).
                    Réponds toujours en JSON strict selon le schéma.
                    """.trimIndent()
                )
            }
        )

    fun collectObservation(
        roots: List<AccessibilityNodeInfo?>,
        foregroundPackage: String?,
        ownPackageName: String,
        screenWidth: Int,
        screenHeight: Int,
        bitmap: Bitmap?
    ): ScreenObservation {
        val texts = ArrayList<String>()
        val nodes = mutableListOf<UiTargetNode>()
        val rect = Rect()

        fun isActionTextCandidate(label: String): Boolean {
            if (label.isEmpty()) return false
            val low = label.lowercase()
            return low.startsWith("@") ||
                low.contains("commencer") ||
                low.contains("vérifier") ||
                low.contains("verifier") ||
                low.contains("tâche suivante") ||
                low.contains("tache suivante") ||
                low.contains("annuler") ||
                low.contains("suivre") ||
                low.contains("suivi") ||
                low.contains("s'abonner") ||
                low.contains("abonner") ||
                low.contains("abonn") ||
                low.contains("follow") ||
                low.contains("demande") ||
                low.contains("requested") ||
                low.contains("envoyer un message") ||
                low == "message" ||
                low.contains("contacter") ||
                low.contains("abonnement sur") ||
                low.contains("j'aime") ||
                low.contains("j’aime") ||
                low.contains("commentaire sur") ||
                low.contains("commenter sur") ||
                low.contains("partage sur") ||
                low.contains("partager sur") ||
                low.contains("trouver des tâches") ||
                low.contains("trouver des taches") ||
                low.contains("toutes les tâches") ||
                low.contains("toutes les taches") ||
                low.contains("type de tâche") ||
                low.contains("type de tache") ||
                low.contains("tous les types") ||
                low == "abonnements" ||
                low == "commentaires" ||
                low == "type" ||
                low == "accueil" ||
                low.contains("aimer") ||
                low.contains("like") ||
                low.contains("capture") ||
                low.contains("envoyer") ||
                low.contains("changer") ||
                low.contains("prévisualiser") ||
                low.contains("previsualiser") ||
                low.contains("photos") ||
                low.contains("collections") ||
                low.contains("terminé") ||
                low.contains("termine") ||
                low.contains("terminer") ||
                low.contains("valider") ||
                low.contains("confirmer") ||
                low.contains("sélectionner") ||
                low.contains("selectionner") ||
                low.contains("ajouter") ||
                low == "ok" ||
                low.startsWith("ok ") ||
                low.contains("utiliser l'application") ||
                low.contains("utiliser l’application") ||
                low.contains("ouvrir") ||
                low.contains("déjà pris") ||
                low.contains("deja pris") ||
                low.contains("mes tâches") ||
                low.contains("mes taches") ||
                low == "tâches" ||
                low == "taches" ||
                low.contains("instagram.co") ||
                low.contains("instagr.am") ||
                low.contains("tiktok.com") ||
                low.contains("vt.tiktok") ||
                low.contains("vm.tiktok") ||
                low.contains("www.instagram") ||
                low.contains("www.tiktok") ||
                low.contains("fermer") ||
                low.contains("close") ||
                low == "x" ||
                low == "×" ||
                low == "✕" ||
                low == "✖" ||
                low.contains("places") ||
                low.contains("indisponible") ||
                low.contains("introuvable") ||
                low.contains("expiré") ||
                low.contains("expire") ||
                low.contains("privé") ||
                low.contains("prive") ||
                low.contains("ne fonctionne pas") ||
                low.contains("plus tard") ||
                low.contains("pas maintenant") ||
                low.contains("not now") ||
                low.contains("non merci") ||
                low.contains("ignorer") ||
                low.contains("une seule fois") ||
                low.contains("toujours") ||
                low.contains("just once") ||
                low.contains("always") ||
                low.contains("pause") ||
                low.contains("patientez") ||
                low.contains("réessayez") ||
                low.contains("reessayez") ||
                low.contains("aucune tâche") ||
                low.contains("aucune tache") ||
                low.contains("limite") ||
                low == "instagram" ||
                low == "tiktok" ||
                low == "tous"
        }

        fun collectDescendantText(rootNode: AccessibilityNodeInfo, depth: Int): String {
            if (depth > 4) return ""
            val parts = mutableListOf<String>()
            val count = rootNode.childCount
            for (i in 0 until count) {
                var child: AccessibilityNodeInfo? = null
                try {
                    child = rootNode.getChild(i) ?: continue
                    if (!child.isVisibleToUser) continue
                    val t = child.text?.toString()?.trim().orEmpty()
                    val d = child.contentDescription?.toString()?.trim().orEmpty()
                    val piece = when {
                        t.isNotEmpty() -> t
                        d.isNotEmpty() -> d
                        else -> collectDescendantText(child, depth + 1)
                    }
                    if (piece.isNotEmpty()) {
                        parts.add(piece)
                        if (parts.size >= 5) break
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { child?.recycle() }
                }
            }
            return parts.joinToString(" • ").replace('\n', ' ').take(100)
        }

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 32) return
            if (nodes.size >= MAX_ELEMENTS && texts.size >= MAX_TEXT_LINES) return

            val pkg = node.packageName?.toString()
            if (pkg == ownPackageName) return

            if (node.isVisibleToUser) {
                val rawText = node.text?.toString()?.trim().orEmpty()
                val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
                val ownLabel = when {
                    rawText.isNotEmpty() && rawDesc.isNotEmpty() && !rawText.equals(rawDesc, ignoreCase = true) ->
                        "$rawText ($rawDesc)"
                    rawText.isNotEmpty() -> rawText
                    rawDesc.isNotEmpty() -> rawDesc
                    else -> ""
                }.replace('\n', ' ').take(100)

                if (ownLabel.isNotEmpty() && texts.size < MAX_TEXT_LINES && texts.lastOrNull() != ownLabel) {
                    texts.add(ownLabel)
                }

                val simpleClass = node.className?.toString()?.substringAfterLast('.') ?: ""
                val isButtonLike = simpleClass.contains("Button", ignoreCase = true)
                val shouldCollectNode = node.isClickable ||
                    node.isCheckable ||
                    isButtonLike ||
                    isActionTextCandidate(ownLabel)

                if (nodes.size < MAX_ELEMENTS && shouldCollectNode) {
                    node.getBoundsInScreen(rect)
                    val w = rect.width()
                    val h = rect.height()
                    val validBox = w >= 12 &&
                        h >= 12 &&
                        rect.centerX() in 0..screenWidth &&
                        rect.centerY() in 0..screenHeight
                    val isGiantBackdrop = ownLabel.isEmpty() &&
                        w > (screenWidth * 0.94f) &&
                        h > (screenHeight * 0.45f)

                    if (validBox && !isGiantBackdrop) {
                        val effectiveLabel = ownLabel.ifEmpty { collectDescendantText(node, 0) }
                        if (effectiveLabel.isNotEmpty() || node.isClickable || isButtonLike) {
                            nodes.add(
                                UiTargetNode(
                                    id = nodes.size + 1,
                                    label = effectiveLabel.ifEmpty {
                                        simpleClass.ifEmpty { "Bouton" }
                                    },
                                    centerX = rect.centerX(),
                                    centerY = rect.centerY(),
                                    width = w,
                                    height = h,
                                    clickable = node.isClickable || node.isCheckable || isButtonLike,
                                    hasOwnLabel = ownLabel.isNotEmpty(),
                                    enabled = node.isEnabled
                                )
                            )
                        }
                    }
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                var child: AccessibilityNodeInfo? = null
                try {
                    child = node.getChild(i)
                    traverse(child, depth + 1)
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { child?.recycle() }
                }
            }
        }

        for (root in roots) {
            traverse(root, 0)
        }

        val scaledBitmap = bitmap?.let { scaleBitmapIfNeeded(it) }
        return ScreenObservation(
            foregroundPackage = foregroundPackage,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            visibleTexts = texts.toList(),
            interactiveNodes = nodes,
            screenshotBitmap = scaledBitmap
        )
    }

    suspend fun analyzeNextStep(
        context: Context,
        observation: ScreenObservation,
        recentHistory: List<String>,
        allowScreenshots: Boolean,
        subscriptionOnlyMode: Boolean,
        workflowContext: String? = null,
        taskRequiresScreenshot: Boolean = false
    ): Result<RobotDecision> {
        if (FirebaseApp.getApps(context).isEmpty()) {
            configureAppCheck(context, null)
        }

        val promptText = buildString {
            appendLine("Écran: ${observation.screenWidth}x${observation.screenHeight}px")
            if (!observation.foregroundPackage.isNullOrBlank()) {
                appendLine("Application au premier plan: ${observation.foregroundPackage}")
            }
            appendLine("Abonnements uniquement (ignorer J'aime): ${if (subscriptionOnlyMode) "OUI" else "NON"}")
            appendLine("Capture preuve requise pour cette tâche: ${if (taskRequiresScreenshot) "OUI" else "NON"}")
            if (!workflowContext.isNullOrBlank()) {
                appendLine("ÉTAT WORKFLOW: $workflowContext")
            }
            appendLine("Capture d'écran autorisée: ${if (allowScreenshots) "OUI" else "NON (ne choisis pas SCREENSHOT)"}")
            if (recentHistory.isNotEmpty()) {
                appendLine("Historique récent:")
                recentHistory.takeLast(6).forEach { appendLine("- $it") }
            }
            if (observation.visibleTexts.isNotEmpty()) {
                appendLine("Textes visibles à l'écran:")
                val promptTexts = if (observation.visibleTexts.size > 125) {
                    observation.visibleTexts.take(60) + observation.visibleTexts.takeLast(65)
                } else {
                    observation.visibleTexts
                }
                promptTexts.forEach { appendLine("• $it") }
            } else {
                appendLine("Textes d'accessibilité absents (analyse principalement l'image).")
            }
            if (observation.interactiveNodes.isNotEmpty()) {
                appendLine("Éléments cliquables [id]:")
                val promptNodes = if (observation.interactiveNodes.size > 125) {
                    observation.interactiveNodes.take(60) + observation.interactiveNodes.takeLast(65)
                } else {
                    observation.interactiveNodes
                }
                promptNodes.forEach { el ->
                    val xp = ((el.centerX * 1000f) / observation.screenWidth.coerceAtLeast(1)).roundToInt()
                    val yp = ((el.centerY * 1000f) / observation.screenHeight.coerceAtLeast(1)).roundToInt()
                    appendLine("[${el.id}] \"${el.label}\" @ (${xp}, ${yp})")
                }
            }
            appendLine("Quelle est l'unique prochaine action la plus logique ?")
        }

        val inputContent = content {
            observation.screenshotBitmap?.let { image(it) }
            text(promptText)
        }

        val nowMs = SystemClock.elapsedRealtime()
        val preferFallback = nowMs < primaryCooldownUntilMs

        val firstModel = if (preferFallback) fallbackModel else primaryModel
        val secondModel = if (preferFallback) primaryModel else fallbackModel
        val firstTimeoutMs = if (preferFallback) FALLBACK_TIMEOUT_MS else PRIMARY_TIMEOUT_MS
        val secondTimeoutMs = if (preferFallback) PRIMARY_TIMEOUT_MS else FALLBACK_TIMEOUT_MS

        suspend fun streamJson(model: com.google.firebase.ai.GenerativeModel, timeoutMs: Long): String =
            withTimeout(timeoutMs) {
                val buffer = StringBuilder()
                model.generateContentStream(inputContent).collect { chunk ->
                    val delta = chunk.text
                    if (!delta.isNullOrEmpty()) {
                        buffer.append(delta)
                    }
                }
                buffer.toString().also {
                    if (it.isBlank()) {
                        throw IllegalStateException("Réponse vide du modèle IA")
                    }
                }
            }

        val rawJson = try {
            streamJson(firstModel, firstTimeoutMs)
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary attempt timed out after ${firstTimeoutMs}ms; falling back", e)
            if (!preferFallback) {
                primaryCooldownUntilMs = SystemClock.elapsedRealtime() + PRIMARY_COOLDOWN_MS
            }
            try {
                streamJson(secondModel, secondTimeoutMs)
            } catch (fallbackCancel: TimeoutCancellationException) {
                Log.e(TAG, "Fallback Firebase AI analysis timed out", fallbackCancel)
                return Result.failure(fallbackCancel)
            } catch (fallbackCancel: CancellationException) {
                throw fallbackCancel
            } catch (secondErr: Exception) {
                Log.e(TAG, "Fallback Firebase AI analysis failed", secondErr)
                return Result.failure(secondErr)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (firstErr: Exception) {
            Log.w(TAG, "Primary attempt failed (${if (preferFallback) FALLBACK_MODEL_NAME else MODEL_NAME}): ${firstErr.message}")
            if (!isTransientOverloadError(firstErr)) {
                Log.e(TAG, "Firebase AI non-transient failure", firstErr)
                return Result.failure(firstErr)
            }
            if (!preferFallback) {
                primaryCooldownUntilMs = SystemClock.elapsedRealtime() + PRIMARY_COOLDOWN_MS
            }
            try {
                streamJson(secondModel, secondTimeoutMs)
            } catch (fallbackCancel: TimeoutCancellationException) {
                Log.e(TAG, "Fallback Firebase AI analysis timed out", fallbackCancel)
                return Result.failure(fallbackCancel)
            } catch (fallbackCancel: CancellationException) {
                throw fallbackCancel
            } catch (secondErr: Exception) {
                Log.e(TAG, "Fallback Firebase AI analysis failed", secondErr)
                return Result.failure(secondErr)
            }
        }

        return try {
            val cleanedJson = extractJsonPayload(rawJson)
            val json = JSONObject(cleanedJson)
            val situation = json.optString("situation", "Analyse en cours").trim().take(48)
            val actionName = json.optString("action", "WAIT")
            var action = runCatching { RobotDecisionAction.valueOf(actionName) }
                .getOrDefault(RobotDecisionAction.WAIT)
            if (!allowScreenshots && action == RobotDecisionAction.SCREENSHOT) {
                action = RobotDecisionAction.WAIT
            }
            val targetId = if (json.has("targetElementId") && !json.isNull("targetElementId")) {
                json.optInt("targetElementId")
            } else null
            val xPermille = if (json.has("xPermille") && !json.isNull("xPermille")) {
                json.optInt("xPermille").coerceIn(10, 990)
            } else null
            val yPermille = if (json.has("yPermille") && !json.isNull("yPermille")) {
                json.optInt("yPermille").coerceIn(10, 990)
            } else null
            val waitSeconds = json.optInt("waitSeconds", 2).coerceIn(0, 15)
            val pausedPlatformRaw = json.optString("pausedPlatform", "NONE").uppercase()
            val pausedPlatform = when (pausedPlatformRaw) {
                "INSTAGRAM", "TIKTOK" -> pausedPlatformRaw
                else -> null
            }
            val pauseSeconds = if (json.has("pauseSeconds") && !json.isNull("pauseSeconds")) {
                json.optInt("pauseSeconds", 180).coerceIn(30, 900)
            } else null

            Result.success(
                RobotDecision(
                    situation = situation,
                    action = action,
                    targetElementId = targetId,
                    xPermille = xPermille,
                    yPermille = yPermille,
                    waitSeconds = waitSeconds,
                    pausedPlatform = pausedPlatform,
                    pauseSeconds = pauseSeconds
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse AI JSON response", e)
            Result.failure(e)
        }
    }

    private fun extractJsonPayload(raw: String): String {
        val trimmed = raw.trim()
        val firstBrace = trimmed.indexOf('{')
        val lastBrace = trimmed.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1)
        }
        return trimmed
    }

    fun isTransientOverloadError(throwable: Throwable?): Boolean {
        if (throwable == null) return false
        if (throwable is TimeoutCancellationException ||
            throwable is RequestTimeoutException ||
            throwable is QuotaExceededException
        ) {
            return true
        }
        val msg = generateSequence(throwable) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
            .lowercase()
        if ("app check" in msg || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)) {
            return false
        }
        if (throwable is ServerException && TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)) {
            return true
        }
        return msg.contains("high demand") ||
            msg.contains("overloaded") ||
            msg.contains("unavailable") ||
            msg.contains("500") ||
            msg.contains("502") ||
            msg.contains("503") ||
            msg.contains("504") ||
            msg.contains("429") ||
            msg.contains("rate limit") ||
            msg.contains("too many requests") ||
            msg.contains("resource exhausted") ||
            msg.contains("resource_exhausted") ||
            msg.contains("deadline exceeded") ||
            msg.contains("try again") ||
            msg.contains("timeout") ||
            msg.contains("timed out") ||
            msg.contains("network") ||
            msg.contains("connection") ||
            msg.contains("unable to resolve host") ||
            msg.contains("failed to connect") ||
            msg.contains("socket") ||
            msg.contains("eof") ||
            msg.contains("reset") ||
            msg.contains("aborted") ||
            msg.contains("internal") ||
            msg.contains("réponse vide")
    }

    fun scaleForAi(source: Bitmap): Bitmap = scaleBitmapIfNeeded(source)

    private fun scaleBitmapIfNeeded(source: Bitmap): Bitmap {
        if (source.width <= MAX_IMAGE_WIDTH) return source
        val ratio = MAX_IMAGE_WIDTH.toFloat() / source.width.toFloat()
        val targetH = (source.height * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, MAX_IMAGE_WIDTH, targetH, true)
    }
}
