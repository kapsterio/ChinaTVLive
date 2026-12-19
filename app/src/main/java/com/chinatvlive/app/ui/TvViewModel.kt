package com.chinatvlive.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chinatvlive.app.data.ChannelRepository
import com.chinatvlive.app.model.Channel
import com.chinatvlive.app.model.PlaylistSource
import com.chinatvlive.app.model.StreamEntry
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TvUiState(
    val allChannels: List<Channel> = emptyList(),
    val groups: List<String> = emptyList(),
    val selectedGroup: String = "全部",
    val currentChannel: Channel? = null,
    val currentStreamIndex: Int = 0,
    val favorites: Set<String> = emptySet(),
    val sources: List<PlaylistSource> = emptyList(),
    val selectedSourceId: String = "",
    val serverUrl: String = "",
    val autoDiscover: Boolean = true,
    val isLoading: Boolean = true,
    val isBuffering: Boolean = false,
    val playbackError: String? = null,
    val playlistError: String? = null,
    val isChannelDrawerOpen: Boolean = false,
    val isSourceDrawerOpen: Boolean = false,
    val showOsd: Boolean = false
) {
    val filteredChannels: List<Channel>
        get() = when (selectedGroup) {
            "全部" -> allChannels
            "收藏" -> allChannels.filter { favorites.contains(it.name) }
            else -> allChannels.filter { it.group == selectedGroup }
        }

    val currentStream: StreamEntry?
        get() = currentChannel?.streams?.getOrNull(currentStreamIndex)
}

class TvViewModel(application: Application) : AndroidViewModel(application) {

    val repository = ChannelRepository(application.applicationContext)

    private val _uiState = MutableStateFlow(
        TvUiState(
            favorites = repository.getFavorites(),
            sources = repository.getAvailableSources(),
            selectedSourceId = repository.getSelectedSourceId(),
            serverUrl = repository.getServerUrl(),
            autoDiscover = repository.isAutoDiscoverEnabled()
        )
    )
    val uiState: StateFlow<TvUiState> = _uiState.asStateFlow()

    private var osdJob: Job? = null

    init {
        loadInitialChannels()
    }

    private fun loadInitialChannels() {
        val cached = repository.getCachedPlaylist()
        if (cached.isNotEmpty()) {
            applyLoadedChannels(cached)
        }
        refreshPlaylist(allowFallback = true)
    }

    fun refreshPlaylist(allowFallback: Boolean = false) {
        val state = _uiState.value
        val source = state.sources.find { it.id == state.selectedSourceId } ?: state.sources.first()
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = it.allChannels.isEmpty(), playlistError = null) }
            val targetUrl = if (source.id == com.chinatvlive.app.model.BuiltinSources.SERVER_SOURCE_ID) {
                val (resolvedUrl, discovered) = repository.resolveServerUrl()
                if (discovered) {
                    _uiState.update {
                        it.copy(
                            sources = repository.getAvailableSources(),
                            serverUrl = resolvedUrl
                        )
                    }
                }
                resolvedUrl
            } else {
                source.url
            }
            val result = repository.fetchPlaylist(targetUrl, allowFallback = allowFallback)
            result.onSuccess { channels ->
                applyLoadedChannels(channels)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        playlistError = "直播源加载失败：${err.message ?: "请检查网络或切换其他源"}"
                    )
                }
            }
        }
    }

    private fun applyLoadedChannels(channels: List<Channel>) {
        val dynamicGroups = channels.map { it.group }.distinct()
        val groups = listOf("全部", "收藏") + dynamicGroups
        val lastName = repository.getLastChannelName()
        val current = _uiState.value.currentChannel
        val targetChannel = when {
            current != null -> channels.find { it.name == current.name } ?: channels.firstOrNull()
            lastName != null -> channels.find { it.name == lastName } ?: channels.firstOrNull()
            else -> channels.firstOrNull { it.name.contains("CCTV", ignoreCase = true) } ?: channels.firstOrNull()
        }

        _uiState.update {
            it.copy(
                allChannels = channels,
                groups = groups,
                selectedGroup = if (groups.contains(it.selectedGroup)) it.selectedGroup else "全部",
                currentChannel = targetChannel,
                currentStreamIndex = 0,
                isLoading = false,
                playlistError = null,
                playbackError = null
            )
        }
        if (targetChannel != null) {
            repository.saveLastChannelName(targetChannel.name)
            triggerOsd()
        }
    }

    fun selectGroup(group: String) {
        _uiState.update { it.copy(selectedGroup = group) }
    }

    fun selectChannel(channel: Channel) {
        repository.saveLastChannelName(channel.name)
        _uiState.update {
            it.copy(
                currentChannel = channel,
                currentStreamIndex = 0,
                playbackError = null,
                isBuffering = true,
                isChannelDrawerOpen = false
            )
        }
        triggerOsd()
    }

    fun nextChannel() {
        val list = _uiState.value.filteredChannels.ifEmpty { _uiState.value.allChannels }
        if (list.isEmpty()) return
        val currentIdx = list.indexOfFirst { it.id == _uiState.value.currentChannel?.id }
        val nextIdx = if (currentIdx < 0) 0 else (currentIdx + 1) % list.size
        selectChannel(list[nextIdx])
    }

    fun previousChannel() {
        val list = _uiState.value.filteredChannels.ifEmpty { _uiState.value.allChannels }
        if (list.isEmpty()) return
        val currentIdx = list.indexOfFirst { it.id == _uiState.value.currentChannel?.id }
        val prevIdx = if (currentIdx <= 0) list.lastIndex else currentIdx - 1
        selectChannel(list[prevIdx])
    }

    fun onPlaybackError(reason: String?) {
        val channel = _uiState.value.currentChannel ?: return
        val nextIndex = _uiState.value.currentStreamIndex + 1
        if (nextIndex < channel.streams.size) {
            _uiState.update {
                it.copy(
                    currentStreamIndex = nextIndex,
                    playbackError = null,
                    isBuffering = true
                )
            }
            triggerOsd()
        } else {
            _uiState.update {
                it.copy(
                    isBuffering = false,
                    playbackError = "当前频道暂时无法播放${if (!reason.isNullOrBlank()) " ($reason)" else ""}"
                )
            }
        }
    }

    fun retryCurrentChannel() {
        _uiState.update {
            it.copy(
                currentStreamIndex = 0,
                playbackError = null,
                isBuffering = true
            )
        }
        triggerOsd()
    }

    fun switchBackupStream() {
        val channel = _uiState.value.currentChannel ?: return
        if (channel.streams.size <= 1) return
        val nextIndex = (_uiState.value.currentStreamIndex + 1) % channel.streams.size
        _uiState.update {
            it.copy(
                currentStreamIndex = nextIndex,
                playbackError = null,
                isBuffering = true
            )
        }
        triggerOsd()
    }

    fun setBuffering(buffering: Boolean) {
        _uiState.update {
            it.copy(
                isBuffering = buffering,
                playbackError = if (!buffering) null else it.playbackError
            )
        }
    }

    fun toggleFavorite(channel: Channel) {
        val updated = repository.toggleFavorite(channel.name)
        _uiState.update { it.copy(favorites = updated) }
    }

    fun openChannelDrawer() {
        _uiState.update { it.copy(isChannelDrawerOpen = true, isSourceDrawerOpen = false) }
    }

    fun openSourceDrawer() {
        _uiState.update { it.copy(isSourceDrawerOpen = true, isChannelDrawerOpen = false) }
    }

    fun closeDrawers() {
        _uiState.update { it.copy(isChannelDrawerOpen = false, isSourceDrawerOpen = false) }
    }

    fun selectSource(source: PlaylistSource) {
        if (source.id == com.chinatvlive.app.model.BuiltinSources.SERVER_SOURCE_ID) {
            enableAutoDiscovery()
            return
        }
        repository.setSelectedSourceId(source.id)
        _uiState.update {
            it.copy(
                selectedSourceId = source.id,
                isSourceDrawerOpen = false,
                isLoading = true,
                playlistError = null
            )
        }
        refreshPlaylist(allowFallback = false)
    }

    fun saveServerUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        repository.setServerUrl(trimmed)
        _uiState.update {
            it.copy(
                sources = repository.getAvailableSources(),
                selectedSourceId = com.chinatvlive.app.model.BuiltinSources.SERVER_SOURCE_ID,
                serverUrl = repository.getServerUrl(),
                autoDiscover = false,
                isSourceDrawerOpen = false,
                isLoading = true,
                playlistError = null
            )
        }
        refreshPlaylist(allowFallback = false)
    }

    fun enableAutoDiscovery() {
        repository.enableAutoDiscovery()
        _uiState.update {
            it.copy(
                sources = repository.getAvailableSources(),
                selectedSourceId = com.chinatvlive.app.model.BuiltinSources.SERVER_SOURCE_ID,
                autoDiscover = true,
                isSourceDrawerOpen = false,
                isLoading = true,
                playlistError = null
            )
        }
        refreshPlaylist(allowFallback = false)
    }

    fun triggerOsd() {
        osdJob?.cancel()
        _uiState.update { it.copy(showOsd = true) }
        osdJob = viewModelScope.launch {
            delay(4000)
            _uiState.update { it.copy(showOsd = false) }
        }
    }
}
