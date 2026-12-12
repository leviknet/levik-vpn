package com.leviknet.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun AppNavigationBar(selected: AppTab, onSelected: (AppTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.surface) {
        Column(
            Modifier.fillMaxWidth().windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            HorizontalDivider(color = colors.outlineVariant)
            BoxWithConstraints(Modifier.widthIn(max = 680.dp).fillMaxWidth()) {
                val scale = LocalDensity.current.fontScale
                val short = maxWidth.value / scale < 340
                val iconsOnly = maxWidth.value / scale < 270
                Row(
                    Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 6.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NavigationDestination.entries.forEach { destination ->
                        val current = selected == destination.tab
                        val interaction = remember { MutableInteractionSource() }
                        val focused by interaction.collectIsFocusedAsState()
                        val pressed by interaction.collectIsPressedAsState()
                        val tint = if (current || focused) colors.primary else colors.onSurfaceVariant
                        val background by animateColorAsState(
                            when {
                                pressed || focused -> colors.primary.copy(alpha = .24f)
                                current -> colors.primaryContainer
                                else -> Color.Transparent
                            },
                            label = "tab indicator",
                        )
                        val name = stringResource(destination.label)
                        Column(
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp)
                                .selectable(
                                    selected = current, role = Role.Tab, interactionSource = interaction,
                                    indication = null, onClick = { onSelected(destination.tab) },
                                ).semantics { if (iconsOnly) contentDescription = name },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Box(
                                Modifier.width(58.dp).height(34.dp).background(background, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painterResource(destination.icon), null,
                                    Modifier.size(24.dp).graphicsLayer {
                                        scaleX = if (pressed) .9f else 1f
                                        scaleY = scaleX
                                    }, tint,
                                )
                            }
                            if (!iconsOnly) {
                                Text(
                                    if (short && destination.tab == AppTab.STATS) {
                                        stringResource(com.leviknet.vpn.R.string.ui_short_stats)
                                    } else name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = tint,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
