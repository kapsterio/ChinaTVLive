package com.chinatvlive.app.ui

import android.view.KeyEvent
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.chinatvlive.app.model.Channel
import com.chinatvlive.app.model.PlaylistSource

@OptIn(UnstableApi::class)
@Composable
fun TvPlayerScreen(
    viewModel: TvViewModel,
    onBackPressedWhenIdle: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val rootFocusRequester = remember { FocusRequester() }

    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            playWhenReady = true
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                android.util.Log.d("ChinaTVLive", "PlaybackState=$playbackState url=${uiState.currentStream?.url}")
                when (playbackState) {
                    Player.STATE_BUFFERING -> viewModel.setBuffering(true)
                    Player.STATE_READY -> viewModel.setBuffering(false)
                    Player.STATE_ENDED -> viewModel.onPlaybackError("直播流已结束")
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                android.util.Log.e("ChinaTVLive", "PlayerError=${error.errorCodeName} msg=${error.message} url=${uiState.currentStream?.url}")
                viewModel.onPlaybackError(error.errorCodeName)
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    val currentStream = uiState.currentStream
    LaunchedEffect(currentStream) {
        if (currentStream != null && currentStream.url.isNotBlank()) {
            val ua = currentStream.userAgent ?: "AptvPlayer-UA"
            val headers = mutableMapOf<String, String>()
            if (!currentStream.referer.isNullOrBlank()) {
                headers["Referer"] = currentStream.referer
            }
            val dataSourceFactory = OkHttpDataSource.Factory(viewModel.repository.httpClient)
                .setUserAgent(ua)
                .apply {
                    if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
                }
            val lowerUrl = currentStream.url.lowercase()
            val isExplicitProgressive = lowerUrl.endsWith(".ts") ||
                lowerUrl.endsWith(".flv") ||
                lowerUrl.contains("/rtp/") ||
                lowerUrl.contains("/udp/")
            val mediaItemBuilder = MediaItem.Builder().setUri(currentStream.url)
            if (!isExplicitProgressive) {
                mediaItemBuilder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
            }
            android.util.Log.d("ChinaTVLive", "Preparing stream: ${currentStream.url} (ua=$ua, hls=${!isExplicitProgressive})")
            val mediaSource = DefaultMediaSourceFactory(dataSourceFactory)
                .createMediaSource(mediaItemBuilder.build())
            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
        }
    }

    // 缓冲超时看门狗：如果单条线路卡在缓冲超过 7 秒，自动切换到下一条备用线路
    LaunchedEffect(uiState.isBuffering, currentStream) {
        if (uiState.isBuffering && currentStream != null) {
            kotlinx.coroutines.delay(7000)
            if (uiState.isBuffering) {
                android.util.Log.w("ChinaTVLive", "Buffering timeout, switching backup stream: ${currentStream.url}")
                viewModel.onPlaybackError("连接超时")
            }
        }
    }

    LaunchedEffect(uiState.isChannelDrawerOpen, uiState.isSourceDrawerOpen) {
        if (!uiState.isChannelDrawerOpen && !uiState.isSourceDrawerOpen) {
            runCatching { rootFocusRequester.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(rootFocusRequester)
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                val native = keyEvent.nativeKeyEvent
                if (native.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false

                if (native.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (uiState.isChannelDrawerOpen || uiState.isSourceDrawerOpen) {
                        viewModel.closeDrawers()
                    } else {
                        onBackPressedWhenIdle()
                    }
                    return@onPreviewKeyEvent true
                }

                if (!uiState.isChannelDrawerOpen && !uiState.isSourceDrawerOpen) {
                    when (native.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                            viewModel.previousChannel()
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                            viewModel.nextChannel()
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER,
                        KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            viewModel.openChannelDrawer()
                            return@onPreviewKeyEvent true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT,
                        KeyEvent.KEYCODE_MENU -> {
                            viewModel.openSourceDrawer()
                            return@onPreviewKeyEvent true
                        }
                    }
                }
                false
            }
    ) {
        // 1. 全屏视频播放器
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                    indication = null
                ) {
                    if (uiState.isChannelDrawerOpen || uiState.isSourceDrawerOpen) {
                        viewModel.closeDrawers()
                    } else {
                        viewModel.openChannelDrawer()
                    }
                }
        )

        // 2. 缓冲指示器
        if (uiState.isBuffering && uiState.playbackError == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    color = Color(0xFF38BDF8),
                    strokeWidth = 4.dp,
                    modifier = Modifier.size(52.dp)
                )
            }
        }

        // 3. 首次加载遮罩
        if (uiState.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xCC090D16)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color(0xFF38BDF8))
                    Spacer(modifier = Modifier.height(16.dp))
                    Text("正在获取免费直播源列表...", color = Color.White, fontSize = 18.sp)
                }
            }
        }

        // 4. 播放错误或列表加载失败提示
        val errorText = uiState.playbackError ?: uiState.playlistError
        if (errorText != null && !uiState.isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x99000000)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xEE1E293B))
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(errorText, color = Color.White, fontSize = 18.sp)
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvButton(text = "重试") {
                            if (uiState.allChannels.isEmpty()) viewModel.refreshPlaylist()
                            else viewModel.retryCurrentChannel()
                        }
                        TvButton(text = "下一频道") { viewModel.nextChannel() }
                        TvButton(text = "切换直播源") { viewModel.openSourceDrawer() }
                    }
                }
            }
        }

        // 5. 底部台标 / OSD 信息条
        AnimatedVisibility(
            visible = uiState.showOsd && !uiState.isChannelDrawerOpen && uiState.currentChannel != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(32.dp)
        ) {
            uiState.currentChannel?.let { channel ->
                OsdBanner(
                    channel = channel,
                    streamIndex = uiState.currentStreamIndex,
                    totalStreams = channel.streams.size
                )
            }
        }

        // 6. 左侧频道选择抽屉（分类 + 频道双栏）
        AnimatedVisibility(
            visible = uiState.isChannelDrawerOpen,
            enter = slideInHorizontally { -it } + fadeIn(),
            exit = slideOutHorizontally { -it } + fadeOut()
        ) {
            ChannelDrawer(
                groups = uiState.groups,
                selectedGroup = uiState.selectedGroup,
                channels = uiState.filteredChannels,
                currentChannel = uiState.currentChannel,
                favorites = uiState.favorites,
                onSelectGroup = viewModel::selectGroup,
                onSelectChannel = viewModel::selectChannel,
                onToggleFavorite = viewModel::toggleFavorite,
                onOpenSources = viewModel::openSourceDrawer
            )
        }

        // 7. 右侧直播源与设置抽屉
        AnimatedVisibility(
            visible = uiState.isSourceDrawerOpen,
            enter = slideInHorizontally { it } + fadeIn(),
            exit = slideOutHorizontally { it } + fadeOut(),
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            SourceDrawer(
                sources = uiState.sources,
                selectedSourceId = uiState.selectedSourceId,
                serverUrl = uiState.serverUrl,
                autoDiscover = uiState.autoDiscover,
                currentChannel = uiState.currentChannel,
                currentStreamIndex = uiState.currentStreamIndex,
                onSelectSource = viewModel::selectSource,
                onRefresh = { viewModel.refreshPlaylist(allowFallback = false) },
                onSwitchBackupStream = viewModel::switchBackupStream,
                onSaveServerUrl = viewModel::saveServerUrl,
                onEnableAutoDiscovery = viewModel::enableAutoDiscovery
            )
        }
    }
}

@Composable
private fun OsdBanner(
    channel: Channel,
    streamIndex: Int,
    totalStreams: Int
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(
                Brush.horizontalGradient(
                    listOf(Color(0xE60F172A), Color(0xCC1E293B))
                )
            )
            .border(1.dp, Color(0x4438BDF8), RoundedCornerShape(16.dp))
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = channel.number.toString().padStart(2, '0'),
            color = Color(0xFF38BDF8),
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.width(18.dp))
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = channel.name,
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.width(10.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0x3338BDF8))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(channel.group, color = Color(0xFF7DD3FC), fontSize = 12.sp)
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "线路 ${streamIndex + 1}/$totalStreams  •  按确定键选台  •  上下键换台  •  右键切换直播源",
                color = Color(0xFF94A3B8),
                fontSize = 13.sp
            )
        }
    }
}

@Composable
private fun ChannelDrawer(
    groups: List<String>,
    selectedGroup: String,
    channels: List<Channel>,
    currentChannel: Channel?,
    favorites: Set<String>,
    onSelectGroup: (String) -> Unit,
    onSelectChannel: (Channel) -> Unit,
    onToggleFavorite: (Channel) -> Unit,
    onOpenSources: () -> Unit
) {
    val channelListState = rememberLazyListState()
    val firstChannelFocus = remember { FocusRequester() }

    LaunchedEffect(channels, currentChannel) {
        val idx = channels.indexOfFirst { it.id == currentChannel?.id }
        if (idx >= 0) {
            channelListState.scrollToItem(idx)
        }
        runCatching { firstChannelFocus.requestFocus() }
    }

    Row(
        modifier = Modifier
            .fillMaxHeight()
            .width(560.dp)
            .background(
                Brush.horizontalGradient(
                    listOf(Color(0xF2090D16), Color(0xE60F172A))
                )
            )
            .padding(vertical = 24.dp, horizontal = 16.dp)
    ) {
        // 分类栏
        Column(
            modifier = Modifier
                .width(150.dp)
                .fillMaxHeight()
        ) {
            Text(
                text = "电视频道",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
            Spacer(modifier = Modifier.height(8.dp))
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(groups) { group ->
                    TvFocusableItem(
                        selected = group == selectedGroup,
                        onClick = { onSelectGroup(group) }
                    ) {
                        Text(
                            text = group,
                            color = if (group == selectedGroup) Color(0xFF38BDF8) else Color.White,
                            fontSize = 16.sp,
                            fontWeight = if (group == selectedGroup) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            TvFocusableItem(selected = false, onClick = onOpenSources) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = null,
                        tint = Color(0xFF94A3B8),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("换源/设置", color = Color(0xFFCBD5E1), fontSize = 14.sp)
                }
            }
        }

        Spacer(modifier = Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .width(1.dp)
                .fillMaxHeight()
                .background(Color(0x22FFFFFF))
        )
        Spacer(modifier = Modifier.width(12.dp))

        // 频道列表栏
        LazyColumn(
            state = channelListState,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (channels.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (selectedGroup == "收藏") "暂无收藏频道" else "该分类暂无频道",
                            color = Color(0xFF94A3B8),
                            fontSize = 16.sp
                        )
                    }
                }
            } else {
                items(channels, key = { it.id }) { channel ->
                    val isPlaying = channel.id == currentChannel?.id
                    val isFav = favorites.contains(channel.name)
                    val itemModifier = if (isPlaying || channel == channels.firstOrNull()) {
                        Modifier.focusRequester(firstChannelFocus)
                    } else {
                        Modifier
                    }

                    TvFocusableItem(
                        selected = isPlaying,
                        onClick = { onSelectChannel(channel) },
                        modifier = itemModifier
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = channel.number.toString().padStart(2, '0'),
                                color = if (isPlaying) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                                fontSize = 14.sp,
                                modifier = Modifier.width(34.dp)
                            )
                            if (!channel.logoUrl.isNullOrBlank()) {
                                AsyncImage(
                                    model = channel.logoUrl,
                                    contentDescription = channel.name,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Tv,
                                    contentDescription = null,
                                    tint = Color(0xFF64748B),
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = channel.name,
                                    color = if (isPlaying) Color(0xFF38BDF8) else Color.White,
                                    fontSize = 16.sp,
                                    fontWeight = if (isPlaying) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (channel.streams.size > 1) {
                                    Text(
                                        text = "${channel.streams.size} 个备用线路",
                                        color = Color(0xFF64748B),
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            IconButton(
                                onClick = { onToggleFavorite(channel) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = if (isFav) Icons.Default.Star else Icons.Default.StarBorder,
                                    contentDescription = "收藏",
                                    tint = if (isFav) Color(0xFFFBBF24) else Color(0xFF64748B),
                                    modifier = Modifier.size(18.dp)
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
private fun SourceDrawer(
    sources: List<PlaylistSource>,
    selectedSourceId: String,
    serverUrl: String,
    autoDiscover: Boolean,
    currentChannel: Channel?,
    currentStreamIndex: Int,
    onSelectSource: (PlaylistSource) -> Unit,
    onRefresh: () -> Unit,
    onSwitchBackupStream: () -> Unit,
    onSaveServerUrl: (String) -> Unit,
    onEnableAutoDiscovery: () -> Unit
) {
    val isCustomActive = selectedSourceId == com.chinatvlive.app.model.BuiltinSources.SERVER_SOURCE_ID && !autoDiscover
    var customEnabled by remember(isCustomActive) { mutableStateOf(isCustomActive) }
    var serverUrlText by remember(serverUrl) { mutableStateOf(serverUrl) }
    val firstFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { firstFocus.requestFocus() }
    }

    val autoSource = sources.firstOrNull { it.id == com.chinatvlive.app.model.BuiltinSources.SERVER_SOURCE_ID }
    val builtinSource = sources.firstOrNull { it.id == com.chinatvlive.app.model.BuiltinSources.BUILTIN_SOURCE_ID }

    Column(
        modifier = Modifier
            .fillMaxHeight()
            .width(380.dp)
            .background(Color(0xF20F172A))
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "直播源设置",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
            TvFocusableItem(
                selected = false,
                onClick = onRefresh,
                modifier = Modifier
                    .width(96.dp)
                    .focusRequester(firstFocus)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = null,
                        tint = Color(0xFF38BDF8),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("刷新", color = Color.White, fontSize = 14.sp)
                }
            }
        }

        if (currentChannel != null && currentChannel.streams.size > 1) {
            Spacer(modifier = Modifier.height(12.dp))
            TvFocusableItem(selected = false, onClick = onSwitchBackupStream) {
                Text(
                    text = "切换备用线路 (${currentStreamIndex + 1}/${currentChannel.streams.size})",
                    color = Color(0xFF7DD3FC),
                    fontSize = 14.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        if (autoSource != null) {
            val isAutoSelected = selectedSourceId == autoSource.id && autoDiscover && !customEnabled
            TvFocusableItem(
                selected = isAutoSelected,
                onClick = {
                    customEnabled = false
                    onEnableAutoDiscovery()
                }
            ) {
                Column {
                    Text(
                        text = "自动发现直播源（默认）",
                        color = if (isAutoSelected) Color(0xFF38BDF8) else Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = serverUrl.ifBlank { "自动搜索局域网服务器" },
                        color = Color(0xFF94A3B8),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (builtinSource != null) {
            val isBuiltinSelected = selectedSourceId == builtinSource.id && !customEnabled
            TvFocusableItem(
                selected = isBuiltinSelected,
                onClick = {
                    customEnabled = false
                    onSelectSource(builtinSource)
                }
            ) {
                Column {
                    Text(
                        text = builtinSource.name,
                        color = if (isBuiltinSelected) Color(0xFF38BDF8) else Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = builtinSource.description,
                        color = Color(0xFF94A3B8),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }

        TvFocusableItem(
            selected = customEnabled || isCustomActive,
            onClick = {
                val next = !customEnabled
                customEnabled = next
                if (!next && isCustomActive) {
                    onEnableAutoDiscovery()
                }
            }
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "自定义直播源",
                        color = if (customEnabled || isCustomActive) Color(0xFF38BDF8) else Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (customEnabled || isCustomActive) "手动输入 M3U / 服务器地址" else "开启后可自行输入地址",
                        color = Color(0xFF94A3B8),
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = customEnabled,
                    onCheckedChange = { checked ->
                        customEnabled = checked
                        if (!checked && isCustomActive) {
                            onEnableAutoDiscovery()
                        }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = Color(0xFF0284C7),
                        uncheckedThumbColor = Color(0xFF94A3B8),
                        uncheckedTrackColor = Color(0xFF334155)
                    )
                )
            }
        }

        AnimatedVisibility(visible = customEnabled) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = serverUrlText,
                    onValueChange = { serverUrlText = it },
                    placeholder = {
                        Text(
                            "http://服务器IP:8765/channels.m3u",
                            color = Color(0xFF64748B),
                            fontSize = 13.sp
                        )
                    },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF38BDF8),
                        unfocusedBorderColor = Color(0xFF334155)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(10.dp))
                TvButton(
                    text = "保存并使用",
                    modifier = Modifier.fillMaxWidth()
                ) {
                    onSaveServerUrl(serverUrlText)
                }
            }
        }
    }
}

@Composable
private fun TvFocusableItem(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    val bgColor = when {
        isFocused -> Color(0x3338BDF8)
        selected -> Color(0x22FFFFFF)
        else -> Color(0x11FFFFFF)
    }
    val borderColor = if (isFocused) Color(0xFF38BDF8) else Color.Transparent

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bgColor)
            .border(2.dp, borderColor, RoundedCornerShape(10.dp))
            .onFocusChanged { isFocused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        content()
    }
}

@Composable
private fun TvButton(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (isFocused) Color(0xFF0284C7) else Color(0xFF334155),
            contentColor = Color.White
        ),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier
            .border(
                width = if (isFocused) 2.dp else 0.dp,
                color = if (isFocused) Color(0xFF38BDF8) else Color.Transparent,
                shape = RoundedCornerShape(8.dp)
            )
            .onFocusChanged { isFocused = it.isFocused }
    ) {
        Text(text, fontSize = 14.sp)
    }
}
