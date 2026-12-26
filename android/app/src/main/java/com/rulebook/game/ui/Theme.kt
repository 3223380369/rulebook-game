package com.rulebook.game.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 《诡夜守则》暗色红金主题（对齐网页版配色） */
private val Bg = Color(0xFF0D0B0E)
private val Panel = Color(0xFF1E1922)
private val BorderC = Color(0xFF352B3A)
private val TextC = Color(0xFFE6DFE6)
private val MutedC = Color(0xFF9A8F9E)
private val Red = Color(0xFFC93B3B)
private val RedDark = Color(0xFF7D1D1D)
private val Gold = Color(0xFFD2A65A)
private val Green = Color(0xFF6DA87B)

object AppColors {
    val bg = Bg; val panel = Panel; val border = BorderC
    val text = TextC; val muted = MutedC
    val red = Red; val redDark = RedDark; val gold = Gold; val green = Green
}

private val Scheme: ColorScheme = darkColorScheme(
    primary = Red,
    onPrimary = Color.White,
    secondary = Gold,
    onSecondary = Color.Black,
    background = Bg,
    onBackground = TextC,
    surface = Panel,
    onSurface = TextC,
    surfaceVariant = Color(0xFF27212D),
    onSurfaceVariant = MutedC,
    outline = BorderC,
    error = Color(0xFFE97C7C),
)

@Composable
fun RulebookTheme(content: @Composable () -> Unit) {
    // 沉浸式暗黑怪谈主题：无论系统明暗，游戏始终用暗色（isSystemInDarkTheme 仅留扩展位）
    isSystemInDarkTheme()
    MaterialTheme(colorScheme = Scheme, content = content)
}
