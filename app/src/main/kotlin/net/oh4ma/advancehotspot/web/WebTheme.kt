package net.oh4ma.advancehotspot.web

import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.json.JSONObject

/**
 * 手機目前的動態配色（Material You），轉成 Material Web 的 `--md-sys-color-*` 名稱，
 * 讓網頁與 App 使用同一組顏色。
 */
fun dynamicThemeJson(context: Context): JSONObject = JSONObject()
    .put("light", dynamicLightColorScheme(context).toTokens())
    .put("dark", dynamicDarkColorScheme(context).toTokens())

private fun ColorScheme.toTokens(): JSONObject {
    val tokens = mapOf(
        "primary" to primary,
        "on-primary" to onPrimary,
        "primary-container" to primaryContainer,
        "on-primary-container" to onPrimaryContainer,
        "inverse-primary" to inversePrimary,
        "secondary" to secondary,
        "on-secondary" to onSecondary,
        "secondary-container" to secondaryContainer,
        "on-secondary-container" to onSecondaryContainer,
        "tertiary" to tertiary,
        "on-tertiary" to onTertiary,
        "tertiary-container" to tertiaryContainer,
        "on-tertiary-container" to onTertiaryContainer,
        "background" to background,
        "on-background" to onBackground,
        "surface" to surface,
        "on-surface" to onSurface,
        "surface-variant" to surfaceVariant,
        "on-surface-variant" to onSurfaceVariant,
        "surface-tint" to surfaceTint,
        "inverse-surface" to inverseSurface,
        "inverse-on-surface" to inverseOnSurface,
        "error" to error,
        "on-error" to onError,
        "error-container" to errorContainer,
        "on-error-container" to onErrorContainer,
        "outline" to outline,
        "outline-variant" to outlineVariant,
        "scrim" to scrim,
        "surface-bright" to surfaceBright,
        "surface-dim" to surfaceDim,
        "surface-container" to surfaceContainer,
        "surface-container-high" to surfaceContainerHigh,
        "surface-container-highest" to surfaceContainerHighest,
        "surface-container-low" to surfaceContainerLow,
        "surface-container-lowest" to surfaceContainerLowest,
    )
    return JSONObject().apply { tokens.forEach { (name, color) -> put(name, color.toHex()) } }
}

private fun Color.toHex(): String = "#%06x".format(toArgb() and 0xFFFFFF)
