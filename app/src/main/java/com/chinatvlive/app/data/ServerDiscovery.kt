package com.chinatvlive.app.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

object ServerDiscovery {

    private const val TAG = "ServerDiscovery"
    const val DISCOVERY_PORT = 8768
    private const val DISCOVERY_QUERY = "CHINATV_DISCOVER"

    suspend fun discoverServerUrl(timeoutMs: Int = 1500): String? = withContext(Dispatchers.IO) {
        val targets = collectBroadcastAddresses()
        val queryBytes = DISCOVERY_QUERY.toByteArray(Charsets.UTF_8)
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 500
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val recvBuf = ByteArray(1024)

            // 最多发两轮广播，提高弱 Wi-Fi 下的发现成功率
            for (round in 0 until 2) {
                if (System.currentTimeMillis() >= deadline) break
                for (addr in targets) {
                    runCatching {
                        val packet = DatagramPacket(queryBytes, queryBytes.size, addr, DISCOVERY_PORT)
                        socket.send(packet)
                    }
                }
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val respPacket = DatagramPacket(recvBuf, recvBuf.size)
                        socket.receive(respPacket)
                        val body = String(respPacket.data, 0, respPacket.length, Charsets.UTF_8).trim()
                        val json = JSONObject(body)
                        if (json.optString("service") == "ChinaTVLive") {
                            val host = respPacket.address.hostAddress ?: continue
                            val port = json.optInt("port", 8765)
                            val path = json.optString("path", "/channels.m3u").let {
                                if (it.startsWith("/")) it else "/$it"
                            }
                            val url = "http://$host:$port$path"
                            Log.i(TAG, "Discovered server via UDP: $url")
                            return@withContext url
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    } catch (_: Throwable) {
                        // ignore malformed packets
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "UDP discovery failed: ${e.message}")
        } finally {
            runCatching { socket?.close() }
        }
        null
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ifAddr in nif.interfaceAddresses) {
                    val addr = ifAddr.address
                    val bcast = ifAddr.broadcast
                    if (addr is Inet4Address && bcast != null) {
                        result.add(bcast)
                    }
                }
            }
        }
        runCatching {
            result.add(InetAddress.getByName("255.255.255.255"))
        }
        return result.toList()
    }
}
