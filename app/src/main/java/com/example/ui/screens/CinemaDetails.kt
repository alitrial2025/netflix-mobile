package com.example.ui.screens

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.compose.SubcomposeAsyncImage
import com.example.R
import com.example.data.local.WatchProgressEntity
import com.example.data.model.Episode
import com.example.data.model.MediaItem
import com.example.data.model.MediaType
import kotlinx.coroutines.launch

internal val cinemaSurface = Color(0xFF0D0D11)
private val ticketInk = Color(0xFF191518)

@Composable
internal fun CinemaArtwork(media: MediaItem, accent: Color, preview: @Composable BoxScope.() -> Unit) {
    val shade = lerp(cinemaSurface, accent, .12f)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = (maxWidth * .78f).coerceIn(232.dp, 380.dp)
        Box(Modifier.fillMaxWidth().height(height)) {
            AsyncImage(media.backdropUrl ?: media.heroPosterUrl ?: media.posterUrl ?: media.bannerDrawableRes,
                null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            preview()
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                0f to Color.Black.copy(alpha = .42f), .38f to Color.Transparent,
                .68f to shade.copy(alpha = .68f), 1f to shade)))
            Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                val fallback: @Composable () -> Unit = {
                    Text(media.title, color = Color.White, textAlign = TextAlign.Center, fontSize = 27.sp,
                        lineHeight = 30.sp, fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Box(Modifier.fillMaxWidth(.69f).height(height * .29f), contentAlignment = Alignment.Center) {
                    if (media.logoUrl.isNullOrBlank()) fallback()
                    else SubcomposeAsyncImage(media.logoUrl, media.title, contentScale = ContentScale.Fit,
                        colorFilter = ColorFilter.tint(Color.White), loading = { fallback() }, error = { fallback() },
                        modifier = Modifier.fillMaxSize().testTag("detail_title_logo"))
                }
                val facts = listOfNotNull(media.releaseYear.takeIf { it > 0 }?.toString(),
                    media.genres.firstOrNull(), media.durationOrSeasons.substringBefore(" ("),
                    media.maturityRating).filter { it.isNotBlank() }
                Text(facts.joinToString("   ·   "), color = Color.White, fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp))
            }
        }
    }
}

@Composable
internal fun CinemaTicket(media: MediaItem, season: Int, episode: Episode?, progress: WatchProgressEntity?,
    accent: Color, saved: Boolean, locked: Boolean, completed: Boolean, busy: Boolean, key: String,
    onPlay: () -> Unit, onSave: () -> Unit, onDownload: () -> Unit) {
    val available = media.type == MediaType.MOVIE || episode != null
    val action = when {
        locked -> "Unlock"
        !available -> "Select episode"
        progress != null -> "Resume"
        else -> "Play"
    }
    val label = when {
        episode != null -> "$action S$season E${episode.episodeNumber}"
        media.type == MediaType.MOVIE && !locked && progress == null -> "Play film"
        else -> action
    }
    val time = when {
        progress != null -> "${((progress.totalSeconds - progress.positionSeconds + 59) / 60).coerceAtLeast(1)}m left"
        episode != null -> episode.durationMinutes.takeIf { it > 0 }?.let { "${it}m" }.orEmpty()
        else -> media.durationOrSeasons
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
        val controls = (maxWidth * .34f).coerceIn(96.dp, 134.dp)
        val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).drawBehind {
            val split = if (rtl) controls.toPx() else size.width - controls.toPx()
            val r = 7.dp.toPx()
            val stub = Path().apply {
                moveTo(0f, 0f)
                lineTo(split-r, 0f)
                cubicTo(split-r, 1.33f*r, split+r, 1.33f*r, split+r, 0f)
                lineTo(size.width, 0f)
                lineTo(size.width, size.height)
                lineTo(split+r, size.height)
                cubicTo(split+r, size.height-1.33f*r, split-r, size.height-1.33f*r, split-r, size.height)
                lineTo(0f, size.height)
                close()
            }
            drawPath(stub, accent)
            val dash = 3.dp.toPx()
            drawLine(ticketInk.copy(alpha = .52f), Offset(split, r+dash), Offset(split, size.height-r-dash),
                1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash)))
        }, verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(enabled = locked || available, onClick = onPlay)
                .testTag("detail_play_button").heightIn(min = 74.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    if (progress != null) CircularProgressIndicator(
                        progress = { (progress.positionSeconds.toFloat() / progress.totalSeconds).coerceIn(0f,1f) },
                        color = ticketInk, trackColor = ticketInk.copy(alpha = .22f),
                        strokeWidth = 2.dp, modifier = Modifier.fillMaxSize())
                    Icon(if (locked) Icons.Default.Lock else Icons.Default.PlayArrow, null,
                        Modifier.size(if (progress == null) 44.dp else 35.dp).background(ticketInk, CircleShape).padding(7.dp),
                        tint = accent)
                }
                Column {
                    Text(label, color = ticketInk, fontSize = 16.sp, lineHeight = 19.sp, fontWeight = FontWeight.ExtraBold)
                    if (time.isNotBlank()) Text(time, color = ticketInk, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
            Row(Modifier.width(controls), horizontalArrangement = Arrangement.SpaceEvenly) {
                IconButton(onSave, Modifier.testTag("detail_my_list_button")) {
                    Icon(if (saved) Icons.Default.Check else Icons.Default.Add,
                        if (saved) "Remove from My List" else "Add to My List", tint = ticketInk)
                }
                IconButton(onDownload, Modifier.testTag("download_action_$key"), enabled = available) {
                    Icon(if (completed) Icons.Default.DownloadDone else if (busy) Icons.Default.Downloading else Icons.Default.FileDownload,
                        if (completed || busy) "Open downloads" else "Download", tint = ticketInk.copy(alpha = if (available) 1f else .35f))
                }
            }
        }
    }
}

@Composable
private fun FilmHoles() {
    Canvas(Modifier.fillMaxWidth().height(4.dp)) {
        val interval = 16.dp.toPx()
        repeat((size.width/interval).toInt()+1) {
            drawRect(Color.White.copy(alpha = .17f), Offset(it*interval, 0f), androidx.compose.ui.geometry.Size(9.dp.toPx(),size.height))
        }
    }
}

@Composable
internal fun EpisodeStrip(pager: PagerState, episodes: List<Episode>, media: MediaItem, accent: Color,
    progress: Map<String, WatchProgressEntity>, locked: Boolean, onPlay: (Episode) -> Unit) {
    val scope = rememberCoroutineScope()
    val selected = episodes.getOrNull(pager.currentPage) ?: return
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilmHoles()
        BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            val side = (maxWidth - minOf(340.dp, maxWidth * .54f)) / 2
            HorizontalPager(pager, contentPadding = PaddingValues(horizontal = side), pageSpacing = 9.dp,
                key = { episodes[it].id }, modifier = Modifier.fillMaxWidth().testTag("episode_strip")) { index ->
                val ep = episodes[index]
                val focused = pager.currentPage == index
                val shape = RoundedCornerShape(10.dp)
                Box(Modifier.fillMaxWidth().aspectRatio(1.99f).clip(shape).background(Color(0xFF24242A))
                    .then(if (focused) Modifier.border(2.dp, accent, shape) else Modifier)
                    .testTag("detail_episode_${ep.id}").clickable {
                        if (focused) onPlay(ep) else scope.launch { pager.animateScrollToPage(index) }
                    }) {
                    AsyncImage(ep.stillUrl ?: media.backdropUrl ?: media.posterUrl, ep.title,
                        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alpha = if (focused) 1f else .53f)
                    Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
                        Color.Black.copy(alpha = .62f), Color.Transparent, Color.Black.copy(alpha = .64f)))))
                    Text(ep.episodeNumber.toString().padStart(2,'0'), Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    if (ep.durationMinutes > 0) Text("${ep.durationMinutes}m", Modifier.align(Alignment.BottomEnd).padding(10.dp),
                        color = Color.White, fontSize = 11.sp)
                    if (focused) Icon(if (locked) Icons.Default.Lock else Icons.Default.PlayArrow, "Play episode ${ep.episodeNumber}",
                        Modifier.align(Alignment.Center).size(36.dp).background(Color.Black.copy(.4f), CircleShape)
                            .border(1.dp, Color.White, CircleShape).padding(7.dp), tint = Color.White)
                    progress[ep.id]?.takeIf { it.totalSeconds > 0 }?.let {
                        Box(Modifier.align(Alignment.BottomStart).fillMaxWidth((it.positionSeconds.toFloat()/it.totalSeconds).coerceIn(0f,1f))
                            .height(5.dp).background(accent))
                    }
                }
            }
        }
        FilmHoles()
        Text("${selected.episodeNumber}. ${selected.title}", color = Color.White, fontSize = 15.sp,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            modifier = Modifier.clickable { onPlay(selected) }.padding(16.dp))
        if (selected.description.isNotBlank()) Text(selected.description, color = Color.LightGray,
            fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.padding(horizontal = 20.dp))
    }
}

@Composable
internal fun CastRow(names: List<String>, members: List<com.example.data.model.CastMember>) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        names.forEach { name ->
            val member = members.firstOrNull { it.name == name }
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth().aspectRatio(.95f).clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF292930)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Person, null, tint = Color.Gray)
                    if (member?.portrait != null) AsyncImage(member.portrait, null,
                        contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
                Text(name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                if (!member?.role.isNullOrBlank()) Text(member?.role.orEmpty(), color = Color.LightGray, fontSize = 12.sp)
            }
        }
        repeat(3 - names.size) { Spacer(Modifier.weight(1f)) }
    }
}
