package com.reelog.tvremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.concurrent.TimeUnit

data class SamsungTv(
    val ip: String,
    val name: String,
    val model: String,
    val macAddress: String? = null,
    /** User's own note for this TV, e.g. "Tele salón". */
    val label: String? = null,
    /** Wi-Fi network (SSID) the phone was on the last time it reached this TV. */
    val ssid: String? = null
) {
    /** What the app shows: the user's note if there is one, else the TV's name. */
    val displayName: String get() = label?.takeIf { it.isNotBlank() } ?: name
}

/** Ranges home routers hand out by default (Xiaomi first: its "MiWiFi" routers use .31). */
private val COMMON_SUBNETS = listOf(
    "192.168.31", "192.168.1", "192.168.0", "192.168.2", "192.168.100", "192.168.178",
    "192.168.50", "192.168.86", "192.168.68", "192.168.10", "192.168.11", "10.0.0", "10.0.1"
)

class SamsungTvDiscovery(private val context: Context) {
    suspend fun discover(): List<SamsungTv> = withContext(Dispatchers.IO) {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val candidates = linkedSetOf<String>()
        candidates += discoverSsdp(network)
        candidates += localSubnetHosts()
        val semaphore = Semaphore(48)
        coroutineScope {
            candidates.map { ip ->
                async(Dispatchers.IO) {
                    semaphore.withPermit { probeSamsungTv(ip, network) }
                }
            }.awaitAll().filterNotNull().distinctBy { it.ip }.sortedBy { it.name.lowercase() }
        }
    }

    /**
     * Search beyond the phone's own network, for when it hangs from a repeater or mesh node in
     * router mode (eero, Deco…) inside the main router's network: there the TV lives in another
     * subnet that neither SSDP nor the local scan can see, but plain connections to it still
     * work. Tries, in order: the subnets of TVs already saved, the subnets of the routers on
     * the way to the Internet (found with a short-TTL ping), then the usual home-router ranges.
     * [onProgress] gets the subnet being scanned ("192.168.31").
     */
    suspend fun discoverExtended(
        knownIps: List<String> = emptyList(),
        /** Also try the routers on the way out and the usual ranges (slower). */
        wide: Boolean = true,
        onProgress: (String) -> Unit = {}
    ): List<SamsungTv> = withContext(Dispatchers.IO) {
        val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val own = ownSubnets()
        val subnets = linkedSetOf<String>()
        // Include the current network's default gateway and every gateway Android exposes.
        // This is more reliable than guessing the repeater's subnet from its SSID.
        gatewayAddresses().mapNotNull(::prefix24).forEach { subnets += it }
        knownIps.mapNotNull(::prefix24).forEach { subnets += it }
        if (wide) {
            // A repeater in router/NAT mode adds a hop. Try the upstream router addresses
            // discovered with TTL-limited probes, then common home-router ranges.
            upstreamRouters().mapNotNull(::prefix24).forEach { subnets += it }
            subnets += COMMON_SUBNETS
            // Cover the common 192.168.x.x layouts that vary by ISP/router configuration.
            // Keep this bounded; never sweep the entire RFC1918 address space.
            (0..20).forEach { subnets += "192.168.$it" }
            (0..3).forEach { subnets += "10.0.$it" }
        }
        subnets.removeAll(own)
        Log.d("TvDiscovery", "Extended search in: $subnets")
        val found = mutableListOf<SamsungTv>()
        val semaphore = Semaphore(96)
        for (subnet in subnets) {
            onProgress(subnet)
            val inSubnet = coroutineScope {
                (1..254).map { host ->
                    async(Dispatchers.IO) { semaphore.withPermit { probeSamsungTv("$subnet.$host", network) } }
                }.awaitAll().filterNotNull()
            }
            found += inSubnet
            // The TV is normally in the first subnet that has one: stop there.
            if (found.isNotEmpty()) break
        }
        found.distinctBy { it.ip }.sortedBy { it.name.lowercase() }
    }

    /** First three numbers of a private IPv4 address ("192.168.31.20" → "192.168.31"). */
    private fun prefix24(ip: String): String? {
        val p = ip.trim().split(".").mapNotNull { it.toIntOrNull() }
        if (p.size != 4 || p.any { it !in 0..255 }) return null
        val private = p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
        return if (private) "${p[0]}.${p[1]}.${p[2]}" else null
    }

    private fun ownSubnets(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }.mapNotNull { (it.address as? Inet4Address)?.hostAddress }
            .mapNotNull(::prefix24).toSet()
    }.getOrDefault(emptySet())

    /** Gateways Android reports for the active network and its routes. */
    private fun gatewayAddresses(): List<String> = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val props = cm.getLinkProperties(cm.activeNetwork) ?: return@runCatching emptyList()
        buildList {
            props.routes.mapNotNull { it.gateway?.hostAddress }.forEach { add(it) }
            props.dnsServers.mapNotNull { it.hostAddress }.forEach { add(it) }
        }.distinct().filter { prefix24(it) != null }
    }.getOrDefault(emptyList())

    /**
     * Private addresses of the routers between the phone and the Internet: a ping with TTL 1,
     * 2 and 3 is answered with "Time to live exceeded" by each hop. Behind a repeater in router
     * mode, hop 2 is the main router, which tells us the TV's network.
     */
    private fun upstreamRouters(): List<String> {
        val result = mutableListOf<String>()
        for (ttl in 1..3) {
            val out = runCatching {
                val proc = ProcessBuilder("ping", "-c", "1", "-W", "1", "-t", ttl.toString(), "8.8.8.8")
                    .redirectErrorStream(true).start()
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor(3, TimeUnit.SECONDS)
                proc.destroy()
                text
            }.getOrNull() ?: continue
            Regex("""[Ff]rom (\d+\.\d+\.\d+\.\d+)""").find(out)?.groupValues?.get(1)
                ?.takeIf { prefix24(it) != null }?.let { result += it }
        }
        return result
    }

    private fun discoverSsdp(network: android.net.Network?): Set<String> {
        val found = linkedSetOf<String>()
        var multicastLock: WifiManager.MulticastLock? = null
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("reeltv-ssdp").apply { setReferenceCounted(false); acquire() }
            DatagramSocket(null).use { socket ->
                network?.bindSocket(socket)
                socket.bind(null)
                socket.soTimeout = 1_300
                socket.broadcast = true
                val targets = listOf(
                    "urn:samsung.com:device:RemoteControlReceiver:1",
                    "ssdp:all"
                )
                for (target in targets) {
                    val request = (
                        "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 1\r\n" +
                        "ST: $target\r\n\r\n"
                    ).toByteArray()
                    socket.send(DatagramPacket(request, request.size, InetAddress.getByName("239.255.255.250"), 1900))
                }
                val deadline = System.currentTimeMillis() + 1_500
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val buffer = ByteArray(8_192)
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val response = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val server = response.substringAfter("SERVER:", "").substringBefore("\r\n")
                        val location = response.substringAfter("LOCATION:", "").substringBefore("\r\n")
                        val sourceIp = packet.address.hostAddress
                        if (server.contains("Samsung", true) || location.contains(":9197/") || response.contains("samsung.com:device:RemoteControlReceiver", true)) {
                            if (sourceIp != null) found += sourceIp
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.d("TvDiscovery", "SSDP discovery unavailable: ${e.message}")
        } finally {
            try { if (multicastLock?.isHeld == true) multicastLock.release() } catch (_: Exception) {}
        }
        return found
    }

    private fun localSubnetHosts(): Set<String> {
        val result = linkedSetOf<String>()
        val addresses = try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val props: LinkProperties? = cm.getLinkProperties(cm.activeNetwork)
            props?.linkAddresses?.mapNotNull { it.address as? Inet4Address }.orEmpty()
        } catch (_: Exception) { emptyList() }

        val wifiInfo = try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val dhcp = wifi.dhcpInfo
            if (dhcp.ipAddress != 0) {
                val bytes = byteArrayOf(
                    (dhcp.ipAddress and 0xff).toByte(),
                    (dhcp.ipAddress shr 8 and 0xff).toByte(),
                    (dhcp.ipAddress shr 16 and 0xff).toByte(),
                    (dhcp.ipAddress shr 24 and 0xff).toByte()
                )
                listOf(InetAddress.getByAddress(bytes) as Inet4Address)
            } else emptyList()
        } catch (_: Exception) { emptyList() }

        val all = (addresses + wifiInfo).distinctBy { it.hostAddress }
        for (address in all) {
            val ipBytes = address.address.map { it.toInt() and 0xff }
            if (ipBytes.size != 4 || ipBytes[0] == 127 || ipBytes[0] == 169) continue
            val prefix = try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.getLinkProperties(cm.activeNetwork)?.linkAddresses
                    ?.firstOrNull { it.address == address }?.prefixLength ?: 24
            } catch (_: Exception) { 24 }
            if (prefix !in 16..30) continue
            val mask = -1 shl (32 - prefix)
            val local = ((ipBytes[0] shl 24) or (ipBytes[1] shl 16) or (ipBytes[2] shl 8) or ipBytes[3])
            val network = local and mask
            val broadcast = network or mask.inv()
            // Avoid accidentally scanning very large networks.
            if (broadcast - network > 1024) continue
            for (host in (network + 1) until broadcast) {
                if (host == local) continue
                val ip = "${(host ushr 24) and 255}.${(host ushr 16) and 255}.${(host ushr 8) and 255}.${host and 255}"
                result += ip
            }
        }
        return result
    }

    private fun probeSamsungTv(ip: String, network: android.net.Network?): SamsungTv? {
        return try {
            val url = URL("http://$ip:8001/api/v2/")
            val connection = ((network?.openConnection(url) ?: url.openConnection()) as java.net.HttpURLConnection).apply {
                connectTimeout = 450
                readTimeout = 450
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (connection.responseCode !in 200..299) return null
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val root = JSONObject(body)
                val device = root.optJSONObject("device") ?: return null
                val type = device.optString("type")
                val description = device.optString("description")
                val name = device.optString("name").takeIf { it.isNotBlank() && it != "null" }
                    ?: device.optString("modelName").takeIf { it.isNotBlank() && it != "null" }
                    ?: "Samsung Smart TV"
                val model = device.optString("modelName").takeIf { it.isNotBlank() && it != "null" }
                    ?: device.optString("model").takeIf { it.isNotBlank() && it != "null" }
                    ?: "Modelo no disponible"
                val mac = sequenceOf("wifiMac", "macAddress", "ethernetMac", "wiredMac")
                    .mapNotNull { key -> device.optString(key).takeIf { it.isNotBlank() && it != "null" } }
                    .firstOrNull()?.uppercase()
                    ?.takeIf { it.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")) }
                if (!type.contains("Samsung", true) && !description.contains("Samsung", true) && !name.contains("Samsung", true)) return null
                SamsungTv(ip, name, model, mac)
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }
}
