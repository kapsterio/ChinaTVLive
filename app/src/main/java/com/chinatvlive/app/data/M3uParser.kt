package com.chinatvlive.app.data

import com.chinatvlive.app.model.Channel
import com.chinatvlive.app.model.StreamEntry

object M3uParser {

    private data class RawEntry(
        val name: String,
        val group: String,
        val logoUrl: String?,
        val stream: StreamEntry
    )

    private val logoRegex = Regex("""tvg-logo="([^"]*)"""")
    private val groupRegex = Regex("""group-title="([^"]*)"""")
    private val nameRegex = Regex("""tvg-name="([^"]*)"""")
    private val uaRegex = Regex("""http-user-agent="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val refRegex = Regex("""http-referrer="([^"]*)"""", RegexOption.IGNORE_CASE)

    // 已知的电视购物广告劫持源 / 短视频循环假源 / 失效阻塞主机黑名单
    private val blockedUrlPatterns = listOf(
        "gslb/zbdq",
        "gslb/dsdq",
        "kwimgs.com",
        "63.141.230.178",
        "38.75.136.137",
        "204.12.221.218",
        "74.91.26.218",
        "198.204.228.26",
        "107.150.60.122",
        "t.061899.xyz",
        "iptv.huuc.edu.cn",
        "www.lizhinas.top",
        "112.27.235.94",
        "175.8.28.207",
        "zby.130519.xyz",
        "148.135.93.213"
    )

    fun parse(content: String): List<Channel> {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return emptyList()

        val rawEntries = if (trimmed.contains("#EXTINF", ignoreCase = true)) {
            parseM3u(trimmed)
        } else {
            parseTxt(trimmed)
        }

        return mergeAndNumber(rawEntries)
    }

    private fun parseM3u(content: String): List<RawEntry> {
        val entries = mutableListOf<RawEntry>()
        val lines = content.lineSequence().map { it.trim() }.toList()

        var pendingName = ""
        var pendingGroup = ""
        var pendingLogo: String? = null
        var pendingUa: String? = null
        var pendingRef: String? = null
        var hasPendingExtInf = false

        for (line in lines) {
            if (line.isEmpty() || line.startsWith("#EXTM3U", ignoreCase = true)) {
                continue
            }
            if (line.startsWith("#EXTVLCOPT:http-user-agent=", ignoreCase = true)) {
                pendingUa = line.substringAfter('=').trim().takeIf { it.isNotEmpty() }
                continue
            }
            if (line.startsWith("#EXTVLCOPT:http-referrer=", ignoreCase = true)) {
                pendingRef = line.substringAfter('=').trim().takeIf { it.isNotEmpty() }
                continue
            }
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                hasPendingExtInf = true
                pendingLogo = logoRegex.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                pendingGroup = groupRegex.find(line)?.groupValues?.getOrNull(1).orEmpty()
                pendingUa = uaRegex.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                pendingRef = refRegex.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                val commaIdx = line.lastIndexOf(',')
                val displayName = if (commaIdx >= 0 && commaIdx + 1 < line.length) {
                    line.substring(commaIdx + 1).trim()
                } else {
                    nameRegex.find(line)?.groupValues?.getOrNull(1).orEmpty().trim()
                }
                pendingName = displayName.ifEmpty { "未命名频道" }
            } else if (!line.startsWith("#") && isValidLiveStreamUrl(line)) {
                if (hasPendingExtInf) {
                    val cleanedName = cleanChannelName(pendingName)
                    if (!isMetaPlaceholder(cleanedName, pendingGroup)) {
                        entries.add(
                            RawEntry(
                                name = cleanedName,
                                group = normalizeGroup(pendingGroup, cleanedName),
                                logoUrl = pendingLogo,
                                stream = StreamEntry(
                                    url = line,
                                    userAgent = pendingUa,
                                    referer = pendingRef
                                )
                            )
                        )
                    }
                    hasPendingExtInf = false
                }
            }
        }
        return entries
    }

    private fun parseTxt(content: String): List<RawEntry> {
        val entries = mutableListOf<RawEntry>()
        var currentGroup = "其他"
        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.contains("#genre#", ignoreCase = true)) {
                currentGroup = line.substringBefore(",").trim().ifEmpty { "其他" }
                continue
            }
            val commaIdx = line.indexOf(',')
            if (commaIdx > 0 && commaIdx + 1 < line.length) {
                val name = cleanChannelName(line.substring(0, commaIdx).trim())
                if (isMetaPlaceholder(name, currentGroup)) continue
                val urlsPart = line.substring(commaIdx + 1).trim()
                for (url in urlsPart.split('#')) {
                    val cleanUrl = url.trim()
                    if (isValidLiveStreamUrl(cleanUrl)) {
                        entries.add(
                            RawEntry(
                                name = name,
                                group = normalizeGroup(currentGroup, name),
                                logoUrl = null,
                                stream = StreamEntry(url = cleanUrl)
                            )
                        )
                    }
                }
            }
        }
        return entries
    }

    private fun mergeAndNumber(entries: List<RawEntry>): List<Channel> {
        val grouped = LinkedHashMap<String, MutableList<RawEntry>>()
        for (entry in entries) {
            val key = "${entry.group}::${entry.name.uppercase()}"
            grouped.getOrPut(key) { mutableListOf() }.add(entry)
        }

        val groupPriority = mapOf(
            "央视" to 0,
            "卫视" to 1,
            "4K频道" to 2,
            "地方台" to 3,
            "港澳台" to 4,
            "影视/少儿" to 5,
            "其他" to 6
        )

        val sortedValues = grouped.values.sortedWith(
            compareBy<MutableList<RawEntry>> { groupPriority[it.first().group] ?: 99 }
                .thenBy { cctvSortKey(it.first().name) }
        )

        return sortedValues.mapIndexed { index, list ->
            val first = list.first()
            // 去重，并让 IPv4 线路排在前面、带自定义 UA 的官方/咪咕线路优先
            val streams = list.map { it.stream }
                .distinctBy { it.url }
                .sortedWith(
                    compareBy<StreamEntry> { if (it.url.contains("[")) 1 else 0 }
                        .thenBy { if (it.userAgent != null) 0 else 1 }
                )
            val logo = list.firstNotNullOfOrNull { it.logoUrl }
            Channel(
                id = "${first.group}_${first.name}_$index",
                number = index + 1,
                name = first.name,
                group = first.group,
                logoUrl = logo,
                streams = streams
            )
        }
    }

    private fun isValidLiveStreamUrl(url: String): Boolean {
        val lower = url.lowercase()
        val isHttp = lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("rtmp://") ||
            lower.startsWith("rtsp://")
        if (!isHttp) return false
        // 过滤购物广告假源和快手 mp4 循环广告
        if (lower.endsWith(".mp4")) return false
        if (blockedUrlPatterns.any { lower.contains(it) }) return false
        return true
    }

    private fun isMetaPlaceholder(name: String, group: String): Boolean {
        return group.contains("更新时间") ||
            name.contains("更新时间") ||
            name.matches(Regex("""^\d{4}-\d{2}-\d{2}.*"""))
    }

    private fun cleanChannelName(name: String): String {
        return name
            .replace(Regex("""\[.*?]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun normalizeGroup(rawGroup: String, channelName: String): String {
        val g = rawGroup.lowercase()
        val n = channelName.lowercase()
        return when {
            g.contains("4k") || n.contains("4k") || n.contains("8k") -> "4K频道"
            n.contains("cctv") || n.contains("cgtn") || g.contains("央视") || g.contains("cctv") -> "央视"
            g.contains("港澳") || g.contains("台湾") || g.contains("香港") || g.contains("澳门") ||
                n.contains("凤凰") || n.contains("tvb") || n.contains("翡翠") || n.contains("明珠") || n.contains("澳亚") -> "港澳台"
            n.contains("卫视") || g.contains("卫视") -> "卫视"
            g.contains("少儿") || g.contains("电影") || g.contains("剧场") || n.contains("电影") || n.contains("少儿") || n.contains("卡通") -> "影视/少儿"
            g.contains("地方") || g.contains("省") || g.contains("市") ||
                n.contains("新闻") || n.contains("都市") || n.contains("公共") || n.contains("影视") -> "地方台"
            rawGroup.isNotBlank() && rawGroup != "未分组" -> rawGroup
            else -> "其他"
        }
    }

    private fun cctvSortKey(name: String): Int {
        val match = Regex("""CCTV[- ]?(\d+)""", RegexOption.IGNORE_CASE).find(name)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 999
    }
}
