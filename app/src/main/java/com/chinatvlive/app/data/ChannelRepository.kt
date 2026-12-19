package com.chinatvlive.app.data

import android.annotation.SuppressLint
import android.content.Context
import com.chinatvlive.app.model.BuiltinSources
import com.chinatvlive.app.model.Channel
import com.chinatvlive.app.model.PlaylistSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class ChannelRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("china_tv_live_prefs", Context.MODE_PRIVATE)

    val httpClient: OkHttpClient = buildPermissiveOkHttpClient()

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun buildPermissiveOkHttpClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
        try {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
            builder.hostnameVerifier { _, _ -> true }
        } catch (_: Throwable) {
            // fallback to default TLS
        }
        return builder.build()
    }

    fun isAutoDiscoverEnabled(): Boolean {
        return prefs.getBoolean(KEY_AUTO_DISCOVER, true)
    }

    fun setAutoDiscoverEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_DISCOVER, enabled).apply()
    }

    fun getServerUrl(): String {
        return prefs.getString(KEY_SERVER_URL, BuiltinSources.DEFAULT_SERVER_URL)
            ?.takeIf { it.isNotBlank() }
            ?: BuiltinSources.DEFAULT_SERVER_URL
    }

    fun setServerUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        val normalized = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "http://$trimmed"
        }
        prefs.edit()
            .putString(KEY_SERVER_URL, normalized)
            .putString(KEY_SOURCE_ID, BuiltinSources.SERVER_SOURCE_ID)
            .putBoolean(KEY_AUTO_DISCOVER, false)
            .apply()
    }

    fun enableAutoDiscovery() {
        prefs.edit()
            .putBoolean(KEY_AUTO_DISCOVER, true)
            .putString(KEY_SOURCE_ID, BuiltinSources.SERVER_SOURCE_ID)
            .apply()
    }

    suspend fun resolveServerUrl(): Pair<String, Boolean> {
        if (isAutoDiscoverEnabled()) {
            val discovered = ServerDiscovery.discoverServerUrl()
            if (!discovered.isNullOrBlank()) {
                prefs.edit().putString(KEY_SERVER_URL, discovered).apply()
                return discovered to true
            }
        }
        return getServerUrl() to false
    }

    fun getAvailableSources(): List<PlaylistSource> {
        val serverUrl = getServerUrl()
        val serverSource = if (isAutoDiscoverEnabled()) {
            PlaylistSource(
                id = BuiltinSources.SERVER_SOURCE_ID,
                name = "自动发现直播源",
                description = serverUrl,
                url = serverUrl
            )
        } else {
            PlaylistSource(
                id = BuiltinSources.SERVER_SOURCE_ID,
                name = "自定义直播源",
                description = serverUrl,
                url = serverUrl
            )
        }
        return listOf(serverSource, BuiltinSources.builtinSource)
    }

    fun getSelectedSourceId(): String {
        val saved = prefs.getString(KEY_SOURCE_ID, null)
        val validIds = getAvailableSources().map { it.id }.toSet()
        return if (saved != null && validIds.contains(saved)) {
            saved
        } else {
            setSelectedSourceId(BuiltinSources.SERVER_SOURCE_ID)
            BuiltinSources.SERVER_SOURCE_ID
        }
    }

    fun setSelectedSourceId(id: String) {
        prefs.edit().putString(KEY_SOURCE_ID, id).apply()
    }

    fun getFavorites(): Set<String> {
        return prefs.getStringSet(KEY_FAVORITES, emptySet()) ?: emptySet()
    }

    fun toggleFavorite(channelName: String): Set<String> {
        val updated = getFavorites().toMutableSet()
        if (updated.contains(channelName)) {
            updated.remove(channelName)
        } else {
            updated.add(channelName)
        }
        prefs.edit().putStringSet(KEY_FAVORITES, updated).apply()
        return updated
    }

    fun getLastChannelName(): String? {
        return prefs.getString(KEY_LAST_CHANNEL, null)
    }

    fun saveLastChannelName(name: String) {
        prefs.edit().putString(KEY_LAST_CHANNEL, name).apply()
    }

    fun getCachedPlaylist(): List<Channel> {
        val cached = prefs.getString(KEY_CACHED_PLAYLIST, null) ?: return emptyList()
        return M3uParser.parse(cached)
    }

    fun loadBuiltinFallbackPlaylist(): List<Channel> {
        return try {
            val body = appContext.assets.open("verified_channels.m3u").bufferedReader().use { it.readText() }
            M3uParser.parse(body)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun fetchPlaylist(sourceUrl: String, allowFallback: Boolean = true): Result<List<Channel>> =
        withContext(Dispatchers.IO) {
            if (sourceUrl.startsWith("asset://")) {
                return@withContext try {
                    val assetName = sourceUrl.removePrefix("asset://")
                    val body = appContext.assets.open(assetName).bufferedReader().use { it.readText() }
                    val parsed = M3uParser.parse(body)
                    if (parsed.isNotEmpty()) {
                        prefs.edit().putString(KEY_CACHED_PLAYLIST, body).apply()
                        Result.success(parsed)
                    } else {
                        Result.failure(IllegalStateException("内置列表为空"))
                    }
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }

            try {
                val request = Request.Builder()
                    .url(sourceUrl)
                    .header("User-Agent", "ChinaTVLive/1.0 (Android TV)")
                    .header("Cache-Control", "no-cache")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val body = response.body?.string().orEmpty()
                    val parsed = M3uParser.parse(body)
                    if (parsed.isNotEmpty()) {
                        prefs.edit().putString(KEY_CACHED_PLAYLIST, body).apply()
                        return@withContext Result.success(parsed)
                    } else {
                        throw IllegalStateException("服务器返回的播放列表为空")
                    }
                }
            } catch (e: Throwable) {
                if (allowFallback) {
                    val cached = getCachedPlaylist()
                    if (cached.isNotEmpty()) {
                        return@withContext Result.success(cached)
                    }
                    val builtin = loadBuiltinFallbackPlaylist()
                    if (builtin.isNotEmpty()) {
                        return@withContext Result.success(builtin)
                    }
                }
                Result.failure(e)
            }
        }

    companion object {
        private const val KEY_SOURCE_ID = "selected_source_id"
        private const val KEY_SERVER_URL = "server_source_url"
        private const val KEY_AUTO_DISCOVER = "auto_discover_server"
        private const val KEY_FAVORITES = "favorite_channels"
        private const val KEY_LAST_CHANNEL = "last_channel_name"
        private const val KEY_CACHED_PLAYLIST = "cached_playlist_raw"
    }
}
