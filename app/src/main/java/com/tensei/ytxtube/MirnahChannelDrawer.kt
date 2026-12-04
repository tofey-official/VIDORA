package com.tensei.ytxtube

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.kyant.backdrop.Backdrop

private val DrawerLiveRed = Color(0xFFCC0000)

private val DrawerFallbackGradients: List<List<Color>> = listOf(
    listOf(Color(0xFF54233F), Color(0xFF833761)),
    listOf(Color(0xFF123A35), Color(0xFF1F8A70)),
    listOf(Color(0xFF2A1064), Color(0xFF6C2BD9)),
    listOf(Color(0xFF1C2A3D), Color(0xFF3B5BDB)),
    listOf(Color(0xFF3D2610), Color(0xFFB0714A)),
)

/**
 * Liquid Glass quick channel drawer for zapping between Mirnah live channels
 * without leaving the player.
 */
@Composable
fun MirnahChannelDrawer(
    state: PlayerState,
    fullscreen: Boolean,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
) {
    val ctx = state.mirnahLiveContext ?: return
    val currentId = state.current?.id?.removePrefix("mirnah_live_")
    val c = MaterialTheme.colorScheme
    val appContext = LocalContext.current
    val sessionCode = remember { MirnahAuth.load(appContext)?.code.orEmpty() }
    val favKeys = MirnahLibraryStore.favoriteKeys(appContext, sessionCode)

    BackHandler(onBack = onDismiss)

    var selectedCatId by rememberSaveable(ctx.currentCategoryId) {
        mutableStateOf(ctx.currentCategoryId)
    }
    var query by rememberSaveable { mutableStateOf("") }

    val catNames = remember(ctx.categories) { ctx.categories.associate { it.id to it.name } }
    val displayedChannels = remember(ctx, selectedCatId, query, favKeys) {
        val base = when (selectedCatId) {
            null -> ctx.allChannels
            "__fav__" -> ctx.allChannels.filter { MirnahLibraryStore.itemKey(MirnahItemKind.LIVE, it.id) in favKeys }
            else -> ctx.channelsByCategory[selectedCatId].orEmpty()
        }
        val q = query.trim()
        if (q.isEmpty()) base else base.filter { it.name.contains(q, ignoreCase = true) }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(selectedCatId, currentId) {
        if (currentId != null && query.isBlank()) {
            val idx = displayedChannels.indexOfFirst { it.id == currentId }
            if (idx >= 0) listState.scrollToItem((idx - 2).coerceAtLeast(0))
        }
    }

    val panelShape = if (fullscreen) {
        RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp)
    } else {
        RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    }
    val spec = glassSpec(
        shape = panelShape,
        tint = glassOverlayFill(0.84f),
        blur = 24.dp,
        refractionHeight = 14.dp,
        refractionAmount = 20.dp,
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.52f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
    ) {
        val panelMod = if (fullscreen) {
            Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .widthIn(min = 290.dp, max = 380.dp)
                .fillMaxWidth(0.45f)
        } else {
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.72f)
        }

        Column(
            modifier = panelMod
                .then(
                    if (backdrop != null) Modifier.liquidGlass(backdrop, spec)
                    else Modifier.clip(panelShape).background(if (GlassQuality.effectsSupported) Color(0xFF141418).copy(alpha = 0.94f) else c.surfaceContainerHigh),
                )
                .border(1.dp, Color.White.copy(alpha = 0.14f), panelShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .then(if (fullscreen) Modifier.statusBarsPadding().navigationBarsPadding() else Modifier.navigationBarsPadding())
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.LiveTv,
                    contentDescription = null,
                    tint = DrawerLiveRed,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "قائمة القنوات (${displayedChannels.size})",
                    color = Color.White,
                    fontFamily = RoundedHeavy,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.12f))
                        .pressable(pressedScale = 0.9f, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "إغلاق",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // Quick search bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            text = "ابحث عن قناة…",
                            color = Color.White.copy(alpha = 0.5f),
                            fontSize = 13.sp,
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        cursorBrush = SolidColor(Color.White),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (query.isNotEmpty()) {
                    Icon(
                        imageVector = Icons.Rounded.Clear,
                        contentDescription = "مسح",
                        tint = Color.White.copy(alpha = 0.75f),
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .clickable { query = "" },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // Category chips
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(vertical = 2.dp),
            ) {
                item(key = "all") {
                    DrawerCategoryChip(
                        label = "الكل",
                        selected = selectedCatId == null,
                        onClick = { selectedCatId = null },
                    )
                }
                item(key = "fav") {
                    DrawerCategoryChip(
                        label = "★ المفضلة",
                        selected = selectedCatId == "__fav__",
                        onClick = { selectedCatId = "__fav__" },
                    )
                }
                items(ctx.categories, key = { it.id }) { cat ->
                    DrawerCategoryChip(
                        label = cat.name,
                        selected = selectedCatId == cat.id,
                        onClick = { selectedCatId = cat.id },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // Channel list
            if (displayedChannels.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "لا توجد قنوات مطابقة",
                        color = Color.White.copy(alpha = 0.7f),
                        fontSize = 13.sp,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    itemsIndexed(displayedChannels, key = { _, ch -> "drawer_${ch.id}" }) { index, ch ->
                        val active = ch.id == currentId
                        val grad = DrawerFallbackGradients[(ch.id.hashCode() and 0x7fffffff) % DrawerFallbackGradients.size]
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (active) Color(0xFFFF334B).copy(alpha = 0.24f)
                                    else Color.White.copy(alpha = 0.07f),
                                )
                                .border(
                                    width = if (active) 1.dp else 0.5.dp,
                                    color = if (active) Color(0xFFFF334B).copy(alpha = 0.75f)
                                    else Color.White.copy(alpha = 0.10f),
                                    shape = RoundedCornerShape(14.dp),
                                )
                                .pressable(pressedScale = 0.97f) {
                                    state.selectMirnahChannel(ch, selectedCatId)
                                    onDismiss()
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${index + 1}",
                                color = if (active) Color.White else Color.White.copy(alpha = 0.6f),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(26.dp),
                            )
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Brush.linearGradient(grad)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = ch.name.trim().firstOrNull()?.toString() ?: "📺",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp,
                                )
                                if (!ch.icon.isNullOrBlank()) {
                                    AsyncImage(
                                        model = ch.icon,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = ch.name,
                                    color = Color.White,
                                    fontWeight = if (active) FontWeight.ExtraBold else FontWeight.SemiBold,
                                    fontSize = 13.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                catNames[ch.categoryId]?.let { catLabel ->
                                    Text(
                                        text = catLabel,
                                        color = Color.White.copy(alpha = 0.65f),
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (sessionCode.isNotBlank()) {
                                val isFav = MirnahLibraryStore.itemKey(MirnahItemKind.LIVE, ch.id) in favKeys
                                Icon(
                                    imageVector = if (isFav) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                    contentDescription = "مفضلة",
                                    tint = if (isFav) Color(0xFFD9A62E) else Color.White.copy(alpha = 0.45f),
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .clickable {
                                            MirnahLibraryStore.toggleFavorite(appContext, sessionCode, MirnahItemKind.LIVE, ch.id)
                                        }
                                        .padding(2.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            if (active) {
                                Spacer(Modifier.width(6.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(DrawerLiveRed)
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = "يعمل",
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.PlayArrow,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.6f),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerCategoryChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Color(0xFFFF334B) else Color.White.copy(alpha = 0.11f))
            .pressable(pressedScale = 0.95f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
