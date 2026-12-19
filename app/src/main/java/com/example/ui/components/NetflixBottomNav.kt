package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.MediaItem
import com.example.data.model.UserProfile
import com.example.ui.viewmodel.NavigationTab

internal fun cinemaAccent(color: Color): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(color.toArgb(), hsv)
    if (hsv[1] < .09f) return Color(0xFFFFB950)
    // Preserve the poster hue while keeping dark glyphs readable on the ticket.
    return Color.hsv(hsv[0], (hsv[1] * 1.8f).coerceIn(.32f, .63f), 1f)
}

@Composable
internal fun rememberCinemaAccent(media: MediaItem): Color {
    val tones by rememberPosterColors(media)
    return remember(tones) { cinemaAccent(tones.first) }
}

@Composable
fun NetflixBottomNav(
    selectedTab: NavigationTab,
    activeProfile: UserProfile,
    onTabSelected: (NavigationTab) -> Unit,
    modifier: Modifier = Modifier,
    isClipsAllowed: Boolean = false,
    ambientColorProvider: () -> Color = { Color.Black },
    detailAccent: Color? = null
) {
    if (!com.example.ui.theme.LocalPlatformDesign.current.originalLayout) {
        PlatformBottomNavigation(selectedTab, activeProfile, onTabSelected, modifier, isClipsAllowed)
        return
    }
    val tabs = remember(isClipsAllowed) {
        buildList {
            add(NavigationTab.HOME)
            if (isClipsAllowed) add(NavigationTab.CLIPS)
            add(NavigationTab.SEARCH)
            add(NavigationTab.MY_NETFLIX)
        }
    }
    val active = tabs.indexOf(selectedTab)
    val position by animateFloatAsState(active.coerceAtLeast(0).toFloat(), tween(340), label = "Dock position")
    val tint by animateColorAsState(detailAccent ?: when (selectedTab) {
        NavigationTab.SEARCH -> Color(0xFFB5C7FF)
        NavigationTab.MY_NETFLIX -> Color(0xFFFFB899)
        NavigationTab.CLIPS -> Color(0xFFFF6958)
        else -> cinemaAccent(ambientColorProvider())
    }, label = "Dock light")
    Box(modifier.fillMaxWidth().navigationBarsPadding().height(navigationControlHeight()).testTag("cinema_nav")) {
        Canvas(Modifier.matchParentSize()) {
            val x = 4.dp.toPx() + (position + .5f) / tabs.size * (size.width - 8.dp.toPx())
            val center = if (layoutDirection == LayoutDirection.Ltr) x else size.width - x
            val y = 19.dp.toPx()
            val unit = minOf(1.dp.toPx(), size.width / tabs.size / 80f)
            val path = Path().apply {
                moveTo(0f, y)
                if (active >= 0) {
                    lineTo(center - 46*unit, y)
                    cubicTo(center - 34*unit, y, center - 34*unit, y+12*unit, center-28*unit, y+22*unit)
                    cubicTo(center-16*unit, y+44*unit, center+16*unit, y+44*unit, center+28*unit, y+22*unit)
                    cubicTo(center+34*unit, y+12*unit, center+34*unit, y, center+46*unit, y)
                }
                lineTo(size.width,y)
                lineTo(size.width,size.height)
                lineTo(0f,size.height)
                close()
            }
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE0D0D11)), endY = 48.dp.toPx()))
            drawPath(path, Color(0xFF1D1D22))
            drawPath(path, Color.White.copy(alpha = .12f), style = Stroke(1.dp.toPx()))
            if (active >= 0) drawCircle(tint, 24*unit, Offset(center, 27.dp.toPx()))
        }
        Row(Modifier.fillMaxSize().padding(start = 4.dp, end = 4.dp, bottom = 8.dp).selectableGroup()) {
            tabs.forEachIndexed { index, tab ->
                val selected = active == index
                val name = when (tab) {
                    NavigationTab.HOME -> "Home"
                    NavigationTab.CLIPS -> "Clips"
                    NavigationTab.SEARCH -> "Search"
                    else -> "My Netflix"
                }
                val raised by animateFloatAsState(if (selected) 1f else 0f, tween(280), label = "Tab lift")
                Box(Modifier.weight(1f).fillMaxHeight().selectable(selected, role = Role.Tab) { onTabSelected(tab) }
                    .testTag("nav_tab_" + name.lowercase().replace(' ', '_'))) {
                    Box(Modifier.align(Alignment.TopCenter).offset(y = 23.dp).size(40.dp).graphicsLayer {
                        translationY = -16.dp.toPx() * raised
                    }, contentAlignment = Alignment.Center) {
                        if (tab == NavigationTab.MY_NETFLIX) {
                            ProfileAvatar(activeProfile, Modifier.graphicsLayer {
                                scaleX = .6f + .4f * raised
                                scaleY = scaleX
                            }.clip(CircleShape), 40.dp)
                        } else {
                            Icon(painterResource(when(tab) {
                                NavigationTab.HOME -> R.drawable.ic_nav_home
                                NavigationTab.CLIPS -> R.drawable.ic_nav_clips
                                else -> R.drawable.ic_nav_search
                            }), null, tint = if (selected) Color(0xFF18171A) else Color(0xFFC4C4CD), modifier = Modifier.size(23.dp))
                        }
                    }
                    Text(name, Modifier.align(Alignment.TopCenter).padding(top = 59.dp),
                        color = if (selected) tint else Color(0xFFC4C4CD), fontSize = 11.sp, lineHeight = 14.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
internal fun navigationControlHeight() = if (LocalDensity.current.fontScale > 1.35f) 120.dp else 84.dp

@Composable
internal fun navigationContentClearance(): androidx.compose.ui.unit.Dp {
    val density = LocalDensity.current
    val inset = with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }
    val design = com.example.ui.theme.LocalPlatformDesign.current
    return (if (design.originalLayout) navigationControlHeight() else platformNavigationHeight()) + 24.dp + inset
}
