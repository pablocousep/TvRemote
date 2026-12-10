package com.reelog.tvremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL

/** What the TV's local REST API (port 8001) says about itself. */
data class TvProbe(
    val reachable: Boolean,
    /** "on", "standby" or null when the model does not report it (pre-2018 TVs). */
    val powerState: String? = null,
    val mac: String? = null,
    val networkType: String? = null
)

object WakeOnLan {
    private val MAC_REGEX = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

    fun normalizeMac(input: String): String? {
        val hex = input.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }
        if (hex.length != 12) return null
        return hex.chunked(2).joinToString(":").takeIf { it.matches(MAC_REGEX) }
    }

    /** Asks the TV for its state. Unreachable usually means deep standby (network off). */
    suspend fun probe(ip: String, timeoutMs: Int = 900): TvProbe = withContext(Dispatchers.IO) {
        try {
            val connection = (URL("http://$ip:8001/api/v2/").openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (connection.responseCode !in 200..299) return@withContext TvProbe(false)
                val device = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    .optJSONObject("device") ?: return@withContext TvProbe(true)
                fun str(key: String) = device.optString(key).takeIf { it.isNotBlank() && it != "null" }
                TvProbe(
                    reachable = true,
                    powerState = str("PowerState")?.lowercase(),
                    mac = sequenceOf("wifiMac", "macAddress", "ethernetMac", "wiredMac")
                        .mapNotNull { str(it)?.let(::normalizeMac) }.firstOrNull(),
                    networkType = str("networkType")
                )
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            TvProbe(false)
        }
    }

    /**
     * Launches an app through the TV's REST API. Returns true when the TV accepted it, false
     * when it answered that the app does not exist, and null when the API is not usable.
     */
    suspend fun restLaunch(ip: String, appId: String): Boolean? = withContext(Dispatchers.IO) {
        try {
            val c = (URL("http://$ip:8001/api/v2/applications/$appId").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 1500
                readTimeout = 2500
                doOutput = true
                setFixedLengthStreamingMode(0)
            }
            try {
                c.outputStream.close()
                when (c.responseCode) {
                    in 200..299 -> true
                    404 -> false
                    else -> null
                }
            } finally {
                c.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Sends one round of magic packets. Every round goes to the global broadcast, to the real
     * broadcast address of each local IPv4 network (not just a guessed /24) and unicast to the
     * TV's last known IP, on UDP ports 9 and 7. When possible the socket is bound to the Wi-Fi
     * network so the packets do not leave through mobile data.
     *
     * Returns a short description of where the packets went, for the diagnostics log.
     */
    suspend fun sendRound(context: Context, macAddress: String, tvIp: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val mac = normalizeMac(macAddress) ?: error("La dirección MAC no es válida")
                val macBytes = mac.split(':').map { it.toInt(16).toByte() }
                val packet = ByteArray(102)
                for (i in 0 until 6) packet[i] = 0xFF.toByte()
                for (i in 0 until 16) for (j in 0 until 6) packet[6 + i * 6 + j] = macBytes[j]

                // Use broadcasts belonging to the phone's active Wi-Fi/Ethernet network.
                // This matters with wired eero nodes: Android may expose stale/virtual
                // interfaces too, and sending through one of those does not reach the TV.
                val targets = linkedSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
                localBroadcasts(context).forEach { targets += it }
                val parts = tvIp.split(".").mapNotNull { it.toIntOrNull() }
                if (parts.size == 4 && parts.all { it in 0..255 }) {
                    targets += InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255")
                    targets += InetAddress.getByName(tvIp)
                }

                var sentCount = 0
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val localNetwork = preferredLocalNetwork(context)
                    if (localNetwork != null) {
                        runCatching { localNetwork.bindSocket(socket) }
                    }
                    // Wi-Fi sends broadcasts at the lowest rate and without retries, and Wi-Fi
                    // repeaters drop some of them: send every packet a few times.
                    repeat(3) { burst ->
                        for (address in targets) for (port in intArrayOf(9, 7)) {
                            if (runCatching { socket.send(DatagramPacket(packet, packet.size, address, port)) }.isSuccess) sentCount++
                        }
                        if (burst < 2) Thread.sleep(40)
                    }
                }
                if (sentCount == 0) error("Android no dejó enviar ningún paquete (¿sin Wi-Fi?)")
                targets.joinToString { it.hostAddress ?: "?" } + " (puertos 9 y 7, x3)"
            }
        }

    /**
     * Full power-on attempt: magic packets every ~1.2 s while polling the TV, for up to
     * [timeoutMs]. Returns the probe that answered, or null if the TV never came up.
     */
    suspend fun wakeAndWait(
        context: Context, mac: String, ip: String,
        timeoutMs: Long = 30_000, log: (String) -> Unit = {},
        /** Keep sending while the TV answers but still reports standby (network standby). */
        untilOn: Boolean = false
    ): TvProbe? {
        if (!sameSubnet(ip)) {
            log("Aviso: el móvil no está en la misma subred que la TV ($ip). Si usas un repetidor, " +
                "ponlo en modo puente/AP (no router) para que el encendido llegue a la TV.")
        }
        val start = System.currentTimeMillis()
        var round = 0
        var last: TvProbe? = null
        while (System.currentTimeMillis() - start < timeoutMs) {
            round++
            val sent = sendRound(context, mac, ip)
            if (round == 1) log(sent.fold({ "Paquetes enviados a $it" }, { "Error al enviar: ${it.localizedMessage}" }))
            // A single failed round (Wi-Fi briefly switching) is not the end: try again.
            if (sent.isFailure) { delay(800); continue }
            val probe = probe(ip, 1000)
            if (probe.reachable) {
                last = probe
                if (!untilOn || probe.powerState != "standby") {
                    log("La TV responde tras ${(System.currentTimeMillis() - start) / 1000.0}s (estado: ${probe.powerState ?: "no informado"})")
                    return probe
                }
            }
            delay(500)
        }
        if (last != null) {
            log("La TV responde pero sigue en reposo tras ${timeoutMs / 1000}s")
            return last
        }
        log("La TV no respondió en ${timeoutMs / 1000}s ($round rondas de paquetes)")
        return null
    }

    /** Whether [ip] is inside one of the phone's own IPv4 networks (the magic packet can reach it). */
    fun sameSubnet(ip: String): Boolean = runCatching {
        val target = InetAddress.getByName(ip).address
        val ifaces = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        val v4 = ifaces.flatMap { it.interfaceAddresses }.filter { it.address is Inet4Address }
        if (v4.isEmpty()) return@runCatching true
        v4.any { ia ->
            val own = ia.address.address
            val bits = ia.networkPrefixLength.toInt().coerceIn(0, 32)
            (0 until 4).all { i ->
                val maskBits = (bits - i * 8).coerceIn(0, 8)
                val mask = if (maskBits == 0) 0 else (0xFF shl (8 - maskBits)) and 0xFF
                (own[i].toInt() and mask) == (target[i].toInt() and mask)
            }
        }
    }.getOrDefault(true)

    /**
     * Broadcast addresses for the active local network. Prefer LinkProperties because
     * NetworkInterface can also expose VPN, stale Wi-Fi and virtual interfaces whose
     * broadcasts are not routed through the socket used for WoL.
     */
    private fun localBroadcasts(context: Context): List<InetAddress> {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
            ?: return emptyList()
        val active = connectivity.activeNetwork
        val fromActiveNetwork = if (active == null) emptyList() else runCatching {
            val links: List<android.net.LinkAddress> =
                connectivity.getLinkProperties(active)?.linkAddresses.orEmpty()
            links.mapNotNull { link: android.net.LinkAddress ->
                val address = link.address as? Inet4Address ?: return@mapNotNull null
                broadcastAddress(address, link.prefixLength)
            }
        }.getOrDefault(emptyList())
        if (fromActiveNetwork.isNotEmpty()) return fromActiveNetwork.distinct()

        // Fallback for Android devices that do not expose LinkProperties as expected.
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .filter { it.address is Inet4Address }
                .mapNotNull { it.broadcast }
        }.getOrDefault(emptyList())
    }

    /** Computes the IPv4 directed-broadcast address from an interface and prefix. */
    private fun broadcastAddress(address: Inet4Address, prefixLength: Int): InetAddress? {
        if (prefixLength !in 0..32) return null
        val b = address.address
        val ip = ((b[0].toInt() and 0xff) shl 24) or
            ((b[1].toInt() and 0xff) shl 16) or
            ((b[2].toInt() and 0xff) shl 8) or
            (b[3].toInt() and 0xff)
        val mask = if (prefixLength == 0) 0 else (-1 shl (32 - prefixLength))
        val broadcast = (ip and mask) or mask.inv()
        return InetAddress.getByAddress(byteArrayOf(
            (broadcast ushr 24).toByte(),
            (broadcast ushr 16).toByte(),
            (broadcast ushr 8).toByte(),
            broadcast.toByte()
        ))
    }

    /**
     * Select the active Wi-Fi/Ethernet network instead of the first matching network in
     * allNetworks. On phones with VPNs or remembered network handles, the first match may
     * not be the interface the user is currently using (for example, the eero Wi-Fi).
     */
    private fun preferredLocalNetwork(context: Context): Network? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val active = cm.activeNetwork
        val activeCaps = active?.let(cm::getNetworkCapabilities)
        if (active != null && activeCaps?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            } == true) return active

        return cm.allNetworks.firstOrNull { network ->
            cm.getNetworkCapabilities(network)?.let {
                (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                    !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        }
    }
}
