package com.example.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.LocalReducedMotion
import com.example.ui.theme.MatherramBrandConfig
import com.example.ui.theme.MatherramIcons
import com.example.ui.theme.MatherramMotion
import com.example.ui.theme.MatherramSpacing
import com.example.ui.theme.MatherramTheme
import com.example.ui.theme.matherramPressScale

private const val HEADER_ASPECT_RATIO = 2156f / 532f

/**
 * Emblema oficial de MATHERRAM.
 */
@Composable
fun MatherramEmblem(
    modifier: Modifier = Modifier,
    size: Dp = 32.dp,
    onBrandRedBackground: Boolean = false,
) {
    val shape = RoundedCornerShape(size * 0.26f)
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .then(
                if (onBrandRedBackground) {
                    Modifier.border(1.dp, Color.White.copy(alpha = 0.28f), shape)
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_matherram_logo),
            contentDescription = "Logotipo MATHERRAM",
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
        )
    }
}

/**
 * Insignia horizontal oficial MATHERRAM.
 */
@Composable
fun MatherramWordmark(
    modifier: Modifier = Modifier,
    showSubtitle: Boolean = false,
    onBrandRedBackground: Boolean = false,
    emblemSize: Dp = 28.dp,
) {
    val ext = MatherramTheme.colors
    val subColor = if (onBrandRedBackground) Color.White.copy(alpha = 0.88f) else ext.textSecondary
    val bannerHeight = (emblemSize + 8.dp).coerceAtLeast(32.dp)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(ext.brandBannerRed)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Image(
                painter = painterResource(id = R.drawable.matherram_header_logo),
                contentDescription = MatherramBrandConfig.COMPANY_NAME,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .height(bannerHeight - 6.dp)
                    .aspectRatio(HEADER_ASPECT_RATIO),
            )
        }
        if (showSubtitle) {
            Text(
                text = MatherramBrandConfig.MODULE_NAME,
                style = MaterialTheme.typography.labelSmall,
                color = subColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Encabezado limpio y actual para el inicio de MATHERRAM.
 */
@Composable
fun MatherramHeaderBanner(
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable () -> Unit = {},
) {
    val ext = MatherramTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.statusBarsPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
                ) {
                    MatherramEmblem(size = 38.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = MatherramBrandConfig.COMPANY_NAME,
                            style = MatherramTheme.opTypography.brandWordmark,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = ext.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(MatherramSpacing.xs))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    actions()
                }
            }
            HorizontalDivider(thickness = 1.dp, color = ext.divider)
        }
    }
}

@Composable
fun MatherramTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    onNavigateBack: (() -> Unit)? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    val ext = MatherramTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.statusBarsPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 60.dp)
                    .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onNavigateBack != null) {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("top_bar_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Regresar",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Spacer(Modifier.width(MatherramSpacing.xxs))
                } else if (leadingContent != null) {
                    leadingContent()
                    if (title.isNotBlank()) {
                        Spacer(Modifier.width(MatherramSpacing.sm))
                    }
                }

                if (title.isNotBlank() || !subtitle.isNullOrBlank()) {
                    Column(modifier = Modifier.weight(1f)) {
                        if (title.isNotBlank()) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
                ) {
                    actions()
                }
            }
            HorizontalDivider(thickness = 1.dp, color = ext.divider)
        }
    }
}

@Composable
fun ConnectivityBanner(
    isOnline: Boolean,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    AnimatedVisibility(
        visible = !isOnline,
        enter = expandVertically(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter),
        ) + fadeIn(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
        ),
        exit = shrinkVertically(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit),
        ) + fadeOut(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
        ),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ext.statusReviewSurface)
                .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)
                .testTag("connectivity_offline_banner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            Icon(
                imageVector = MatherramIcons.CloudOff,
                contentDescription = "Sin conexión",
                tint = ext.statusReview,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Sin conexión · Guardando en este teléfono",
                style = MaterialTheme.typography.labelMedium,
                color = ext.statusReview,
            )
        }
    }
}

@Composable
fun MatherramPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    icon: ImageVector? = null,
    accentStyle: Boolean = true,
    testTag: String? = null,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    val interactionSource = remember { MutableInteractionSource() }
    val containerColor = if (accentStyle) ext.brandRed else ext.softBlack
    val contentColor = if (accentStyle) ext.onBrandRed else ext.onSoftBlack
    val taggedModifier = if (testTag != null) modifier.testTag(testTag) else modifier

    val disabledBg = if (ext.isDark) Color(0xFF282D3B) else Color(0xFFD3D9E5)
    val disabledFg = if (ext.isDark) Color(0xFF8A92A6) else Color(0xFF474E5E)
    val isInteractive = enabled && !loading

    Button(
        onClick = onClick,
        enabled = isInteractive,
        interactionSource = interactionSource,
        shape = MaterialTheme.shapes.small,
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp,
            disabledElevation = 0.dp,
        ),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = disabledBg,
            disabledContentColor = disabledFg,
        ),
        contentPadding = PaddingValues(horizontal = MatherramSpacing.md, vertical = 12.dp),
        modifier = taggedModifier
            .heightIn(min = MatherramSpacing.minTouchTarget)
            .matherramPressScale(interactionSource, enabled = isInteractive),
    ) {
        val leadingState = when {
            loading -> 1
            icon != null -> 2
            else -> 0
        }
        AnimatedContent(
            targetState = leadingState,
            transitionSpec = {
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) togetherWith
                    fadeOut(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) using
                    SizeTransform(clip = false)
            },
            label = "primary_btn_leading",
        ) { state ->
            when (state) {
                1 -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = contentColor,
                    )
                    Spacer(Modifier.width(MatherramSpacing.xs))
                }
                2 -> if (icon != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(MatherramSpacing.xs))
                    }
                }
                else -> Unit
            }
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MatherramSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    destructive: Boolean = false,
    testTag: String? = null,
) {
    val ext = MatherramTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val contentColor = if (destructive) ext.statusIncident else MaterialTheme.colorScheme.onSurface
    val borderColor = if (destructive) ext.statusIncident.copy(alpha = 0.6f) else ext.borderStrong
    val containerColor = if (destructive) ext.statusIncidentSurface else ext.surfaceSubtle
    val disabledBg = if (ext.isDark) Color(0xFF1A1E28) else Color(0xFFF1F3F7)
    val taggedModifier = if (testTag != null) modifier.testTag(testTag) else modifier

    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, if (enabled) borderColor else ext.divider),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = disabledBg,
            disabledContentColor = ext.textTertiary,
        ),
        contentPadding = PaddingValues(horizontal = MatherramSpacing.md, vertical = 12.dp),
        modifier = taggedModifier
            .heightIn(min = MatherramSpacing.minTouchTarget)
            .matherramPressScale(interactionSource, enabled = enabled),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(MatherramSpacing.xs))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MatherramTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    supportingText: String? = null,
    isError: Boolean = false,
    singleLine: Boolean = true,
    enabled: Boolean = true,
    isPassword: Boolean = false,
    prefixText: String? = null,
    leadingIcon: ImageVector? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    testTag: String? = null,
) {
    val ext = MatherramTheme.colors
    val taggedModifier = if (testTag != null) modifier.testTag(testTag) else modifier
    var passwordVisible by rememberSaveable { mutableStateOf(false) }

    val effectiveTrailing: (@Composable () -> Unit)? = if (isPassword) {
        {
            IconButton(
                onClick = { passwordVisible = !passwordVisible },
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("${testTag ?: "password"}_visibility_toggle"),
            ) {
                Icon(
                    imageVector = if (passwordVisible) MatherramIcons.VisibilityOff else MatherramIcons.Visibility,
                    contentDescription = if (passwordVisible) "Ocultar contraseña" else "Mostrar contraseña",
                    tint = ext.textSecondary,
                )
            }
        }
    } else {
        trailingContent
    }

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
        placeholder = placeholder?.let { { Text(it, color = ext.textTertiary) } },
        supportingText = supportingText?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
        prefix = prefixText?.let {
            {
                Text(
                    text = it,
                    style = MatherramTheme.opTypography.productCode,
                    color = ext.textSecondary,
                )
            }
        },
        isError = isError,
        singleLine = singleLine,
        enabled = enabled,
        visualTransformation = if (isPassword && !passwordVisible) PasswordVisualTransformation() else VisualTransformation.None,
        leadingIcon = leadingIcon?.let {
            {
                Icon(
                    imageVector = it,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = ext.textSecondary,
                )
            }
        },
        trailingIcon = effectiveTrailing,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        shape = MaterialTheme.shapes.small,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = ext.brandRed,
            unfocusedBorderColor = ext.borderStrong,
            focusedContainerColor = MaterialTheme.colorScheme.surface,
            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
            focusedLabelColor = ext.brandRedText,
            unfocusedLabelColor = ext.textSecondary,
            errorBorderColor = ext.statusIncident,
            errorLabelColor = ext.statusIncident,
        ),
        modifier = taggedModifier.fillMaxWidth(),
    )
}

enum class StatusTone {
    PENDING,
    REVIEW,
    CORRECT,
    INCIDENT,
    NEUTRAL,
}

/**
 * Etiqueta tipo cápsula moderna que combina color, icono/indicador y texto legible,
 * con transición suave de color y texto cuando cambia de estado.
 */
@Composable
fun StatusTag(
    label: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    val (targetBg, targetFg) = when (tone) {
        StatusTone.PENDING -> ext.statusPendingSurface to ext.statusPending
        StatusTone.REVIEW -> ext.statusReviewSurface to ext.statusReview
        StatusTone.CORRECT -> ext.statusCorrectSurface to ext.statusCorrect
        StatusTone.INCIDENT -> ext.statusIncidentSurface to ext.statusIncident
        StatusTone.NEUTRAL -> ext.surfaceSubtle to ext.textPrimary
    }
    val bg by animateColorAsState(
        targetValue = targetBg,
        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
        label = "status_tag_bg",
    )
    val fg by animateColorAsState(
        targetValue = targetFg,
        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
        label = "status_tag_fg",
    )

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(12.dp),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(fg),
            )
        }
        AnimatedContent(
            targetState = label,
            transitionSpec = {
                fadeIn(MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion)) togetherWith
                    fadeOut(MatherramMotion.tweenSpec(90, reducedMotion)) using
                    SizeTransform(clip = false)
            },
            label = "status_tag_label",
        ) { currentLabel ->
            Text(
                text = currentLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailingText: String? = null,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
) {
    val ext = MatherramTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = MatherramSpacing.md,
                vertical = MatherramSpacing.xs,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MatherramTheme.opTypography.sectionLabel,
            color = ext.textSecondary,
        )
        when {
            actionLabel != null && onActionClick != null -> {
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(onClick = onActionClick)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = ext.brandRedText,
                    )
                }
            }
            trailingText != null -> {
                Text(
                    text = trailingText,
                    style = MatherramTheme.opTypography.tableNumber,
                    color = ext.textSecondary,
                )
            }
        }
    }
}

/**
 * Barra de progreso redondeada (5dp) con interpolación suave de avance y color.
 */
@Composable
fun OperationalProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    barColor: Color = MatherramTheme.colors.brandRed,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    val clamped = progress.coerceIn(0f, 1f)
    val animatedProgress by animateFloatAsState(
        targetValue = clamped,
        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.ProgressMs, reducedMotion, MatherramMotion.EaseStandard),
        label = "op_progress_fraction",
    )
    val animatedColor by animateColorAsState(
        targetValue = barColor,
        animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
        label = "op_progress_color",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(5.dp)
            .clip(CircleShape)
            .background(ext.surfaceSubtle),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(animatedProgress.coerceIn(0f, 1f))
                .height(5.dp)
                .clip(CircleShape)
                .background(animatedColor),
        )
    }
}

/**
 * Tarjeta estructurada con margen horizontal, esquinas suaves de 16dp y borde sutil.
 */
@Composable
fun HairlineSection(
    modifier: Modifier = Modifier,
    backgroundColor: Color = MaterialTheme.colorScheme.surface,
    content: @Composable ColumnScope.() -> Unit,
) {
    val ext = MatherramTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MatherramSpacing.md)
            .clip(MaterialTheme.shapes.medium)
            .background(backgroundColor)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium),
        content = content,
    )
}

/**
 * Contenedor estructurado con borde sutil y esquinas de 16dp.
 */
@Composable
fun StructuredPanel(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val ext = MatherramTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium),
        content = content,
    )
}

/**
 * Pestañas horizontales modernas con indicador inferior animado en rojo institucional.
 */
@Composable
fun MatherramUnderlineTabs(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(androidx.compose.foundation.rememberScrollState())
                .padding(horizontal = MatherramSpacing.md),
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.lg),
        ) {
            options.forEach { (key, label) ->
                val selected = key == selectedKey
                val indicatorWidth by animateDpAsState(
                    targetValue = if (selected) 30.dp else 0.dp,
                    animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                    label = "tab_indicator_width",
                )
                val textColor by animateColorAsState(
                    targetValue = if (selected) MaterialTheme.colorScheme.onSurface else ext.textSecondary,
                    animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                    label = "tab_text_color",
                )
                Column(
                    modifier = Modifier
                        .clickable { onSelect(key) }
                        .heightIn(min = 48.dp)
                        .testTag("tab_$key"),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        ),
                        color = textColor,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .width(indicatorWidth)
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(if (indicatorWidth > 0.dp) ext.brandRed else Color.Transparent),
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = ext.divider)
    }
}

/**
 * Selector segmentado suave estilo cápsula con transición animada.
 */
@Composable
fun MatherramSegmentedControl(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(ext.surfaceSubtle)
            .border(1.dp, ext.divider, MaterialTheme.shapes.small)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (key, label) ->
            val selected = key == selectedKey
            val bgColor by animateColorAsState(
                targetValue = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
                animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                label = "segment_bg",
            )
            val borderColor by animateColorAsState(
                targetValue = if (selected) ext.borderStrong else Color.Transparent,
                animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                label = "segment_border",
            )
            val textColor by animateColorAsState(
                targetValue = if (selected) MaterialTheme.colorScheme.onSurface else ext.textSecondary,
                animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                label = "segment_text",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(bgColor)
                    .border(1.dp, borderColor, RoundedCornerShape(9.dp))
                    .clickable { onSelect(key) }
                    .padding(horizontal = MatherramSpacing.xs, vertical = 6.dp)
                    .testTag("segment_$key"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    ),
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Filtros horizontales estilo pill con transición animada y objetivo táctil >= 48dp.
 */
@Composable
fun FilterChipBar(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        options.forEach { (key, label) ->
            val selected = key == selectedKey
            val bg by animateColorAsState(
                targetValue = if (selected) ext.brandRed else MaterialTheme.colorScheme.surface,
                animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                label = "chip_bg",
            )
            val fg by animateColorAsState(
                targetValue = if (selected) ext.onBrandRed else MaterialTheme.colorScheme.onSurface,
                animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                label = "chip_fg",
            )
            val borderCol by animateColorAsState(
                targetValue = if (selected) ext.brandRed else ext.borderStrong,
                animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
                label = "chip_border",
            )
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clickable { onSelect(key) }
                    .testTag("filter_chip_$key"),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(bg)
                        .border(1.dp, borderCol, CircleShape)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = fg,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

data class MatherramNavDestination(
    val route: String,
    val label: String,
    val icon: ImageVector,
    val testTag: String,
)

@Composable
fun MatherramBottomNavBar(
    destinations: List<MatherramNavDestination>,
    currentRoute: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    val currentOnSelect by rememberUpdatedState(onSelect)
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.navigationBarsPadding()) {
            HorizontalDivider(thickness = 1.dp, color = ext.divider)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(66.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                destinations.forEach { dest ->
                    key(dest.route) {
                        val isSelected = currentRoute == dest.route
                        val tint by animateColorAsState(
                            targetValue = if (isSelected) ext.brandRedText else ext.textSecondary,
                            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                            label = "nav_tint",
                        )
                        val pillBg by animateColorAsState(
                            targetValue = if (isSelected) ext.brandRedTint else Color.Transparent,
                            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                            label = "nav_pill_bg",
                        )
                        val pillHorizontalPadding by animateDpAsState(
                            targetValue = if (isSelected) 16.dp else 10.dp,
                            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                            label = "nav_pill_padding",
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (isSelected && !reducedMotion) 1.06f else 1f,
                            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion),
                            label = "nav_icon_scale",
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(12.dp))
                                .semantics { selected = isSelected }
                                .clickable(role = Role.Tab) { currentOnSelect(dest.route) }
                                .testTag(dest.testTag),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(pillBg)
                                    .padding(horizontal = pillHorizontalPadding, vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = dest.icon,
                                    contentDescription = dest.label,
                                    tint = tint,
                                    modifier = Modifier
                                        .size(22.dp)
                                        .graphicsLayer {
                                            scaleX = iconScale
                                            scaleY = iconScale
                                        },
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = dest.label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = tint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EmptyStateBlock(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    icon: ImageVector = MatherramIcons.Inbox,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val ext = MatherramTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(MatherramSpacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(ext.surfaceSubtle),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = ext.textSecondary,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = ext.textSecondary,
            textAlign = TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(MatherramSpacing.xs))
            MatherramPrimaryButton(
                text = actionLabel,
                onClick = onAction,
            )
        }
    }
}

@Composable
fun ErrorStateBlock(
    message: String,
    onRetry: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(MatherramSpacing.md)
            .clip(MaterialTheme.shapes.medium)
            .background(ext.statusIncidentSurface)
            .border(1.dp, ext.statusIncident.copy(alpha = 0.35f), MaterialTheme.shapes.medium)
            .padding(MatherramSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            Icon(
                imageVector = MatherramIcons.ErrorOutline,
                contentDescription = "Error",
                tint = ext.statusIncident,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "Algo salió mal",
                style = MaterialTheme.typography.titleSmall,
                color = ext.statusIncident,
            )
        }
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (onRetry != null) {
            MatherramSecondaryButton(
                text = "Reintentar",
                onClick = onRetry,
                testTag = "error_retry_button",
            )
        }
    }
}

@Composable
fun MatherramConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
) {
    val ext = MatherramTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            MatherramDialogEntrance {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ext.textSecondary,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("dialog_confirm_button"),
            ) {
                Text(
                    text = confirmLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (destructive) ext.statusIncident else ext.brandRedText,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("dialog_cancel_button"),
            ) {
                Text(
                    text = "Cancelar",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                )
            }
        },
    )
}

/**
 * Entrada sutil y natural para el contenido de diálogos modales (sin rebotes ni bloqueos).
 */
@Composable
fun MatherramDialogEntrance(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val animAlpha = remember(reducedMotion) {
        Animatable(if (reducedMotion) 1f else 0f)
    }
    LaunchedEffect(reducedMotion) {
        if (!reducedMotion && animAlpha.value < 1f) {
            animAlpha.animateTo(
                targetValue = 1f,
                animationSpec = MatherramMotion.tweenSpec(
                    ms = MatherramMotion.StandardMs,
                    reducedMotion = false,
                    easing = MatherramMotion.EaseEnter,
                ),
            )
        }
    }
    Box(modifier = modifier.graphicsLayer { alpha = animAlpha.value }) {
        content()
    }
}

/**
 * Barra de progreso indeterminada ligera para operaciones activas (extracción, sincronización, subida).
 */
@Composable
fun MatherramIndeterminateProgressBar(
    modifier: Modifier = Modifier,
    barColor: Color = MatherramTheme.colors.brandRed,
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    if (reducedMotion) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(barColor.copy(alpha = 0.65f)),
        )
    } else {
        LinearProgressIndicator(
            modifier = modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape),
            color = barColor,
            trackColor = ext.surfaceSubtle,
        )
    }
}

/**
 * Bloque skeleton discreto sin shaders pesados, optimizado para teléfonos de gama baja/media.
 */
@Composable
fun MatherramSkeletonBox(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(8.dp),
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    val alpha = if (reducedMotion) {
        0.65f
    } else {
        val transition = rememberInfiniteTransition(label = "skeleton_pulse")
        val animatedAlpha by transition.animateFloat(
            initialValue = 0.45f,
            targetValue = 0.85f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = MatherramMotion.SkeletonPulseMs, easing = MatherramMotion.EaseStandard),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "skeleton_alpha",
        )
        animatedAlpha
    }
    Box(
        modifier = modifier
            .clip(shape)
            .graphicsLayer { this.alpha = alpha }
            .background(ext.divider),
    )
}

@Composable
fun MatherramSkeletonCard(
    modifier: Modifier = Modifier,
) {
    val ext = MatherramTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = MatherramSpacing.md)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, ext.divider, MaterialTheme.shapes.medium)
            .padding(MatherramSpacing.md),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MatherramSkeletonBox(modifier = Modifier.width(120.dp).height(16.dp))
            MatherramSkeletonBox(modifier = Modifier.width(78.dp).height(20.dp), shape = CircleShape)
        }
        MatherramSkeletonBox(modifier = Modifier.fillMaxWidth(0.76f).height(14.dp))
        MatherramSkeletonBox(modifier = Modifier.fillMaxWidth().height(5.dp), shape = CircleShape)
        MatherramSkeletonBox(modifier = Modifier.fillMaxWidth(0.48f).height(12.dp))
    }
}

@Composable
fun MatherramSkeletonList(
    count: Int = 4,
    modifier: Modifier = Modifier,
    testTag: String = "skeleton_loading_list",
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = MatherramSpacing.md)
            .testTag(testTag),
        verticalArrangement = Arrangement.spacedBy(MatherramSpacing.sm),
    ) {
        repeat(count.coerceIn(1, 8)) {
            MatherramSkeletonCard()
        }
    }
}

/**
 * Confirmación visual clara para guardar, sincronizar o completar tareas.
 */
@Composable
fun MatherramOperationConfirmBanner(
    message: String?,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    onDismiss: (() -> Unit)? = null,
    testTag: String = "operation_confirm_banner",
) {
    val ext = MatherramTheme.colors
    val reducedMotion = LocalReducedMotion.current
    val visible = !message.isNullOrBlank()
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.StandardMs, reducedMotion, MatherramMotion.EaseEnter),
        ) + fadeIn(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
        ),
        exit = shrinkVertically(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion, MatherramMotion.EaseExit),
        ) + fadeOut(
            animationSpec = MatherramMotion.tweenSpec(MatherramMotion.FastMs, reducedMotion),
        ),
        modifier = modifier,
    ) {
        val bg = if (isError) ext.statusIncidentSurface else ext.statusCorrectSurface
        val fg = if (isError) ext.statusIncident else ext.statusCorrect
        val icon = if (isError) MatherramIcons.ErrorOutline else Icons.Default.CheckCircle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(bg)
                .padding(horizontal = MatherramSpacing.md, vertical = MatherramSpacing.xs)
                .testTag(testTag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(MatherramSpacing.xs),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = message.orEmpty(),
                style = MaterialTheme.typography.labelLarge,
                color = fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cerrar aviso",
                        tint = fg,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}
