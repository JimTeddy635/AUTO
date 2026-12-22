package com.example.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class LiveCaptureStatus(val label: String) {
    WAITING("EN ATTENTE"),
    RUNNING("EN COURS"),
    STOPPED("ARRÊTÉ")
}

/**
 * État de visibilité du panneau flottant partagé avec le lanceur.
 */
object LiveCaptureCoordinator {

    private val _isOverlayVisible = MutableStateFlow(false)
    val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()

    fun updateOverlayVisible(visible: Boolean) {
        _isOverlayVisible.value = visible
    }
}
