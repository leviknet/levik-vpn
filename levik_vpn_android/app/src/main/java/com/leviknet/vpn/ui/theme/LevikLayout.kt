package com.leviknet.vpn.ui.theme

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Adapt ornament and whitespace, never the system density or text scale. */
internal data class LevikLayout(val inset: Dp, val dialHeight: Dp, val gap: Dp)

internal fun levikLayout(width: Dp, height: Dp, fontScale: Float): LevikLayout {
    val narrow = width < 360.dp
    val space = height - 145.dp * (fontScale - 1f).coerceIn(0f, 1f)
    return LevikLayout(
        inset = if (narrow) 14.dp else 20.dp,
        dialHeight = minOf((space - 445.dp).coerceIn(172.dp, 280.dp), width * 0.72f),
        gap = when {
            space < 630.dp -> 6.dp
            space < 705.dp -> 12.dp
            else -> 21.dp
        },
    )
}
