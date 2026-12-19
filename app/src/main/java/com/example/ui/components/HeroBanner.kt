package com.example.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import com.example.data.model.MediaItem
import kotlinx.coroutines.launch
import kotlin.math.abs

/** One pager drives the visible artwork, actions and curved poster rail. */
@Composable
internal fun HeroBanner(
    items: List<MediaItem>, height: Dp, networkAvailable: Boolean,
    inList: (MediaItem) -> Boolean, locked: (MediaItem) -> Boolean,
    onPlay: (MediaItem) -> Unit, onList: (MediaItem) -> Unit, onInfo: (MediaItem) -> Unit,
    onVisible: suspend (MediaItem) -> Unit, onColors: (Color, Color) -> Unit
) {
    val loop = items.size >= 6
    val pager = rememberPagerState(initialPage = if (loop) items.size * 500 else 0,
        pageCount = { if (loop) items.size * 1001 else items.size })
    val scope = rememberCoroutineScope()
    val media = items[pager.currentPage % items.size]
    val saved = inList(media)
    val restricted = locked(media)
    val colors by rememberPosterColors(media)
    val accent = remember(colors) { cinemaAccent(colors.first) }
    LaunchedEffect(colors) { onColors(colors.first, colors.second) }
    val settled = items[pager.settledPage % items.size]
    LaunchedEffect(settled.id, settled.type, networkAvailable) { if (networkAvailable) onVisible(settled) }

    Column(Modifier.fillMaxWidth().background(Color(0xFF0D0D11)), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(height).testTag("hero_banner_card")) {
            val width = maxWidth
            Crossfade(media, animationSpec = tween(320), label = "Featured artwork") { item ->
                val art = item.heroPosterUrl ?: item.backdropUrl ?: item.posterUrl ?: item.bannerDrawableRes
                var failed by remember(art, networkAvailable) { mutableStateOf(false) }
                AsyncImage(rememberPosterRequest(if (failed) posterModel(item) else art, width, height), item.title,
                    Modifier.fillMaxSize().clickable { onInfo(media) }, contentScale = ContentScale.Crop, onError = { failed = true })
            }
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                0f to Color.Black.copy(.72f), .38f to Color.Black.copy(.1f), .7f to Color.Black.copy(.58f),
                1f to Color(0xFF0D0D11))))
            Column(Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                var logoFailed by remember(media.id, media.logoUrl, networkAvailable) { mutableStateOf(false) }
                if (!media.logoUrl.isNullOrBlank() && !logoFailed) {
                    AsyncImage(rememberPosterRequest(media.logoUrl, width * .66f, height * .21f), media.title,
                        contentScale = ContentScale.Fit, onError = { logoFailed = true }, colorFilter = ColorFilter.tint(Color.White),
                        modifier = Modifier.fillMaxWidth(.7f).height(height * .21f).testTag("hero_title_logo"))
                } else {
                    Text(media.title, fontSize = 30.sp, lineHeight = 33.sp, fontWeight = FontWeight.Black,
                        color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                }
                Text(listOfNotNull(media.releaseYear.takeIf { it > 0 }?.toString(), media.genres.firstOrNull(),
                    media.durationOrSeasons.substringBefore(" (")).joinToString("   ·   "), color = Color.White,
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(vertical = 12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) {
                    val circle = Modifier.size(48.dp).border(1.dp, Color.White.copy(.55f), CircleShape)
                    IconButton({ onList(media) }, circle.testTag("hero_my_list")) {
                        Icon(if (saved) Icons.Default.Check else Icons.Default.Add, if (saved) "Remove from My List" else "Add to My List", tint = Color.White)
                    }
                    Button({ onPlay(media) }, Modifier.widthIn(min = 128.dp).heightIn(min = 48.dp).testTag("hero_play"),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black)) {
                        Icon(if (restricted) Icons.Default.Lock else Icons.Default.PlayArrow, null)
                        Text(if (restricted) "Unlock" else "Play", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    IconButton({ onInfo(media) }, circle.testTag("hero_info")) {
                        Icon(Icons.Default.Info, "Details", tint = Color.White)
                    }
                }
            }
        }
        if (items.size > 1) BoxWithConstraints(Modifier.fillMaxWidth()) {
            val w = maxWidth
            val card = w * .166f
            val step = w * .16f
            val h = card * 1.5f
            Canvas(Modifier.fillMaxWidth().height(w * .38f)) {
                val cx = size.width / 2
                val top = 13.dp.toPx()
                for (tick in -40..40) {
                    val d = tick / 80f
                    val y = top + d*d*size.width*.4f
                    val p = Offset(cx + d*size.width, y)
                    drawLine(Color.White.copy(.38f), p, p + Offset(0f, if (tick%5 == 0) 5.dp.toPx() else 2.dp.toPx()))
                }
                val radius = 6.dp.toPx()
                drawPath(Path().apply {
                    moveTo(cx,top-radius); lineTo(cx+radius,top); lineTo(cx,top+radius); lineTo(cx-radius,top); close()
                }, accent)
            }
            HorizontalPager(pager, contentPadding = PaddingValues(horizontal = (w-card)/2), pageSpacing = step-card,
                modifier = Modifier.fillMaxWidth().padding(top = 25.dp).height(h + 30.dp).testTag("home_reel")) { index ->
                val item = items[index % items.size]
                val focused = index == pager.currentPage
                Box(Modifier.width(card).height(h+30.dp).zIndex(if (focused) 1f else 0f)
                    .clickable { if (focused) onInfo(item) else scope.launch { pager.animateScrollToPage(index) } }
                    .testTag("reel_${item.type}_${item.id}")) {
                    AsyncImage(rememberPosterRequest(posterModel(item) ?: item.bannerDrawableRes, card, h),
                        item.title, contentScale = ContentScale.Crop, modifier = Modifier.size(card, h).graphicsLayer {
                            val offset = index - pager.currentPage - pager.currentPageOffsetFraction
                            rotationZ = offset * 8f
                            translationY = (offset*offset*4 + minOf(abs(offset),1f)*5).dp.toPx()
                            scaleX = 1f - minOf(abs(offset),1f)*.2f
                            scaleY = scaleX
                            alpha = (1f-abs(offset)*.12f).coerceIn(.4f,1f)
                        }.clip(RoundedCornerShape(8.dp)))
                }
            }
            Box(Modifier.align(Alignment.TopCenter).padding(top = 22.dp).size(card+6.dp,h+6.dp)
                .border(2.dp, Color.White, RoundedCornerShape(11.dp)))
        }
    }
}
