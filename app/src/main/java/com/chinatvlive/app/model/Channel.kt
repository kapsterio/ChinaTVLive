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

    val fallbackSources: List<PlaylistSource> = listOf(
        PlaylistSource(
            id = "verified_local",
            name = "内置实测兜底源（离线可用）",
            description = "服务器未启动时的内置备用列表，含实测央视与卫视",
            url = "asset://verified_channels.m3u"
        ),
        PlaylistSource(
            id = "vbskycn_ipv4",
            name = "vbskycn IPv4 在线源",
            description = "每6小时自动检测更新，含广电官方与国内运营商线路",
            url = "https://live.zbds.top/tv/iptv4.m3u"
        ),
        PlaylistSource(
            id = "suxuang_ipv4",
            name = "suxuang 人工维护在线源",
            description = "人工维护高清源，含咪咕/百视通与 4K 频道",
            url = "https://gh-proxy.org/raw.githubusercontent.com/suxuang/myIPTV/main/ipv4.m3u"
        ),
        PlaylistSource(
            id = "guovin_filtered",
            name = "Guovin 在线全集（已过滤购物台）",
            description = "自动屏蔽购物台假源后的央视/卫视/地方台合集",
            url = "https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/result.m3u"
        )
    )
}
