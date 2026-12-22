package com.example.ui.theme

import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer

/**
 * Tokens de movimiento sobrios y consistentes para MATHERRAM.
 * Duraciones pensadas para respuesta inmediata en operación de bodega (120–240 ms)
 * sin rebotes exagerados ni efectos decorativos costosos.
 */
object MatherramMotion {
    const val FastMs = 120
    const val StandardMs = 180
    const val EmphasizedMs = 240
    const val ProgressMs = 220
    const val ScanConfirmMs = 220
    const val SkeletonPulseMs = 950

    const val PressScale = 0.975f

    val EaseStandard: Easing = FastOutSlowInEasing
    val EaseEnter: Easing = LinearOutSlowInEasing
    val EaseExit: Easing = FastOutLinearInEasing
    val EaseGentle: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    fun duration(ms: Int, reducedMotion: Boolean): Int = if (reducedMotion) 0 else ms.coerceAtLeast(0)

    fun <T> tweenSpec(
        ms: Int = StandardMs,
        reducedMotion: Boolean = false,
        easing: Easing = EaseStandard,
    ): TweenSpec<T> = tween(
        durationMillis = duration(ms, reducedMotion),
        easing = easing,
    )
}

val LocalReducedMotion = staticCompositionLocalOf { false }

/**
 * Detecta la preferencia del sistema ("Quitar animaciones" / escala de animación en 0)
 * de manera segura en dispositivos reales y entornos de prueba JVM/Robolectric.
 */
fun isSystemReducedMotion(context: Context): Boolean {
    val animatorsEnabled = runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
    if (!animatorsEnabled) return true
    val scale = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
    }.getOrDefault(1f)
    return scale <= 0f
}

/**
 * Microinteracción táctil inmediata: escala sutil al presionar con costo mínimo (graphicsLayer).
 */
fun Modifier.matherramPressScale(
    interactionSource: InteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = MatherramMotion.PressScale,
): Modifier = composed {
    val reducedMotion = LocalReducedMotion.current
    val isPressed by interactionSource.collectIsPressedAsState()
    val targetScale = if (enabled && isPressed && !reducedMotion) pressedScale else 1f
    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = MatherramMotion.tweenSpec(
            ms = 90,
            reducedMotion = reducedMotion,
            easing = MatherramMotion.EaseStandard,
        ),
        label = "press_scale",
    )
    if (reducedMotion) {
        this
    } else {
        this.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    }
}

val MatherramTheme.reducedMotion: Boolean
    @Composable
    @ReadOnlyComposable
    get() = LocalReducedMotion.current
