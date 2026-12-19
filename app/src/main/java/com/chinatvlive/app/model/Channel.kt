package com.chinatvlive.app.model

data class StreamEntry(
    val url: String,
    val userAgent: String? = null,
    val referer: String? = null
)

data class Channel(
    val id: String,
    val number: Int,
    val name: String,
    val group: String,
    val logoUrl: String? = null,
    val streams: List<StreamEntry>
) {
    val primaryStream: StreamEntry?
        get() = streams.firstOrNull()
}

data class PlaylistSource(
    val id: String,
    val name: String,
    val description: String,
    val url: String
)

object BuiltinSources {
    const val SERVER_SOURCE_ID = "my_server"
    const val DEFAULT_SERVER_HOST = "192.168.31.102"
    const val DEFAULT_SERVER_PORT = 8765
    const val DEFAULT_SERVER_PATH = "/channels.m3u"

    val DEFAULT_SERVER_URL: String
        get() = "http://" + DEFAULT_SERVER_HOST + ":" + DEFAULT_SERVER_PORT + DEFAULT_SERVER_PATH

    const val BUILTIN_SOURCE_ID = "verified_local"

    val builtinSource = PlaylistSource(
        id = BUILTIN_SOURCE_ID,
        name = "内置直播源",
        description = "离线可用备用列表",
        url = "asset://verified_channels.m3u"
    )

    val fallbackSources: List<PlaylistSource> = listOf(builtinSource)
}
