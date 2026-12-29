package com.projeto.zdraw.ar

import android.content.Context
import com.google.ar.core.Anchor
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState

enum class SurfaceMode {
    HORIZONTAL, // Chão / tapetes de Corpus Christi
    VERTICAL    // Paredes / murais
}

class ArSessionManager(private val context: Context) {

    var session: Session? = null
        private set

    var surfaceMode: SurfaceMode = SurfaceMode.HORIZONTAL
        private set

    var isLocked: Boolean = false
        private set

    var activeAnchor: Anchor? = null
        private set

    private var planeDetectionEnabled: Boolean = true

    fun createSession(): Session {
        val newSession = Session(context)
        applyConfig(newSession, enablePlaneFinding = true)
        session = newSession
        return newSession
    }

    fun setSurfaceMode(mode: SurfaceMode) {
        surfaceMode = mode
        val current = session ?: return
        if (!isLocked) {
            applyConfig(current, enablePlaneFinding = true)
        }
    }

    fun lockAnchor(frame: Frame, screenX: Float, screenY: Float): Boolean {
        val currentSession = session ?: return false
        val hit = frame.hitTest(screenX, screenY).firstOrNull { hitResult ->
            val trackable = hitResult.trackable
            if (trackable is Plane && trackable.trackingState == TrackingState.TRACKING) {
                when (surfaceMode) {
                    SurfaceMode.HORIZONTAL -> trackable.type == Plane.Type.HORIZONTAL_UPWARD_FACING
                    SurfaceMode.VERTICAL -> trackable.type == Plane.Type.VERTICAL
                }
            } else {
                false
            }
        } ?: return false

        activeAnchor?.detach()
        activeAnchor = hit.createAnchor()
        isLocked = true

        // Pausa deteção de novos planos após bloquear para reduzir carga
        applyConfig(currentSession, enablePlaneFinding = false)
        return true
    }

    fun unlockAnchor() {
        val current = session ?: return
        activeAnchor?.detach()
        activeAnchor = null
        isLocked = false
        applyConfig(current, enablePlaneFinding = true)
    }

    private fun applyConfig(targetSession: Session, enablePlaneFinding: Boolean) {
        planeDetectionEnabled = enablePlaneFinding
        val config = targetSession.config.apply {
            planeFindingMode = if (!enablePlaneFinding) {
                Config.PlaneFindingMode.DISABLED
            } else {
                when (surfaceMode) {
                    SurfaceMode.HORIZONTAL -> Config.PlaneFindingMode.HORIZONTAL
                    SurfaceMode.VERTICAL -> Config.PlaneFindingMode.VERTICAL
                }
            }
            focusMode = Config.FocusMode.AUTO
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        }
        targetSession.configure(config)
    }
}
