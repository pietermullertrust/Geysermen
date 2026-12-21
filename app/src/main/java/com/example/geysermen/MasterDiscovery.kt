package com.example.geysermen

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Single endpoint shared by the UI and the foreground watchdog service.
 * No controller IP or public IP is compiled into the app.
 */
internal object MasterDiscovery {
    private const val TAG = "MasterDiscovery"
    private const val ID = "GEYSERMAN-MASTER"
    private const val DISCOVERY_PORT = 10200
    private const val STATUS_PORT = 9000
    private const val PREFS = "geysermen"
    private const val MANUAL_HOST_KEY = "manual_master_ip"
    private const val LAST_LAN_HOST_KEY = "last_lan_master_ip"
    private const val LAST_HOST_KEY = "last_master_ip"

    @Volatile var host: String? = null
        private set

    private var lastAttempt = -10_000L
    private var lastScan = -60_000L

    // A manual address is intentionally restricted to a private IPv4 LAN.
    // This supports routed networks (including the emulator's virtual network)
    // without guessing a different subnet or compiling an installation IP in.
    fun isPrivateIpv4(candidate: String): Boolean {
        val parts = candidate.split('.')
        if (parts.size != 4) return false
        val bytes = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' } ||
                (part.length > 1 && part.startsWith('0'))) return false
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return false
        }
        return bytes[0] == 10 ||
            (bytes[0] == 172 && bytes[1] in 16..31) ||
            (bytes[0] == 192 && bytes[1] == 168)
    }

    fun manualHost(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(MANUAL_HOST_KEY, null)

    // Call only from a background thread. Never save or select an unverified
    // endpoint. A failed test leaves the existing configuration untouched.
    @Synchronized
    fun setManualHost(context: Context, candidate: String): Boolean {
        val ip = candidate.trim()
        if (!isPrivateIpv4(ip) || !statusWorks(ip, 2000, 5000)) return false

        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(MANUAL_HOST_KEY, ip)
            .putString(LAST_LAN_HOST_KEY, ip)
            .putString(LAST_HOST_KEY, ip)
            .apply()
        host = ip
        lastAttempt = SystemClock.elapsedRealtime()
        Log.i(TAG, "Verified and saved manually configured master at $ip")
        return true
    }

    @Synchronized
    fun clearManualHost(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(MANUAL_HOST_KEY)
            .remove(LAST_HOST_KEY)
            .apply()
        host = null
        lastAttempt = -10_000L
        lastScan = -60_000L
        Log.i(TAG, "Automatic master discovery enabled")
    }

    @Synchronized
    fun resolve(context: Context, failedHost: String? = null): String? {
        val current = host
        // A concurrent request may have selected a new endpoint already.
        if (current != null && failedHost != current) return current
        // Never return a known failed endpoint during the retry cooldown.
        if (current != null && failedHost == current) host = null
        val now = SystemClock.elapsedRealtime()
        if (now - lastAttempt < 4000L) return host
        lastAttempt = now

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // Explicit manual mode works even when the target is not on the
        // emulator's own virtual subnet. Do not silently switch to a different
        // controller if this selected address goes offline.
        val manual = prefs.getString(MANUAL_HOST_KEY, null)
        if (!manual.isNullOrBlank()) {
            if (isPrivateIpv4(manual) && statusWorks(manual, 2000, 5000)) {
                host = manual
                prefs.edit().putString(LAST_HOST_KEY, manual).apply()
                Log.i(TAG, "Verified configured TCP master at $manual")
                return manual
            }
            host = null
            Log.w(TAG, "Configured master $manual unavailable; retrying in manual mode")
            return null
        }

        val remembered = prefs.getString(LAST_LAN_HOST_KEY, null)
        val interfaces = ipv4Interfaces()
        Log.i(TAG, "Local IPv4 interfaces: " +
                interfaces.joinToString { "${it.address.hostAddress}/${it.networkPrefixLength}" })
        Log.i(TAG, "Remembered LAN master: ${remembered ?: "(none)"}")

        // Try the remembered address first, before any UDP discovery. In
        // automatic mode restrict this to the current LAN; use explicit manual
        // mode for a routed LAN such as the Android emulator.
        if (!remembered.isNullOrBlank() && isPrivateIpv4(remembered) &&
            onLocalSubnet(remembered, interfaces) && statusWorks(remembered)) {
            host = remembered
            prefs.edit().putString(LAST_HOST_KEY, remembered).apply()
            Log.i(TAG, "Verified remembered LAN master at $remembered")
            return remembered
        }

        // UDP remains an optional automatic discovery mechanism.
        val discovered = discover(interfaces, remembered)
        if (discovered != null) {
            host = discovered
            prefs.edit().putString(LAST_LAN_HOST_KEY, discovered)
                .putString(LAST_HOST_KEY, discovered).apply()
            Log.i(TAG, "Discovered $ID at $discovered")
            return discovered
        }

        // Broadcast discovery may be blocked by a router/extender or the
        // firmware may use a different announcement format. As a fallback,
        // find the master directly on the phone's private LAN using port 9000.
        // Rate-limit scanning so normal polling cannot continuously scan the LAN.
        val scanNow = SystemClock.elapsedRealtime()
        if (scanNow - lastScan >= 30_000L) {
            lastScan = scanNow
            val scanned = scanLocalSubnet(interfaces)
            if (scanned != null) {
                host = scanned
                prefs.edit().putString(LAST_LAN_HOST_KEY, scanned)
                    .putString(LAST_HOST_KEY, scanned).apply()
                Log.i(TAG, "Discovered master by verified TCP STATUS at $scanned")
                return scanned
            }
        }

        // Remote access is optional: use a configured hostname (e.g. DDNS/VPN),
        // never a compiled-in public IP. A fresh install has no remote endpoint.
        val remote = prefs.getString("remote_master_host", null)
        if (!remote.isNullOrBlank() && statusWorks(remote)) {
            host = remote
            prefs.edit().putString(LAST_HOST_KEY, remote).apply()
            Log.i(TAG, "Verified configured remote master at $remote")
            return remote
        }

        host = null
        Log.w(TAG, "Master unavailable; discovery will retry")
        return null
    }

    fun requireHost(context: Context): String =
        host ?: resolve(context) ?: throw IOException(
            manualHost(context)?.let { "Configured master $it is unavailable" }
                ?: "Master not discovered yet; use Master connection to enter its IP"
        )

    private fun ipv4Interfaces(): List<InterfaceAddress> {
        return try {
            val result = mutableListOf<InterfaceAddress>()
            val all = NetworkInterface.getNetworkInterfaces()
            while (all != null && all.hasMoreElements()) {
                val iface = all.nextElement()
                if (iface.isUp && !iface.isLoopback) {
                    result.addAll(iface.interfaceAddresses.filter {
                        it.address is Inet4Address && it.broadcast != null &&
                                it.address.isSiteLocalAddress
                    })
                }
            }
            result
        } catch (e: Exception) {
            Log.w(TAG, "Network interface enumeration failed", e)
            emptyList()
        }
    }

    private fun onLocalSubnet(candidate: String, interfaces: List<InterfaceAddress>): Boolean {
        return try {
            // This fallback is only for a previously saved numeric LAN address.
            if (!Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(candidate)) return false
            val bytes = InetAddress.getByName(candidate).address
            if (bytes.size != 4) return false
            interfaces.any { ia ->
                val local = ia.address.address
                val prefix = ia.networkPrefixLength.toInt()
                if (prefix !in 1..32 || local.size != 4) false
                else (0 until 4).all { i ->
                    val bits = (prefix - i * 8).coerceIn(0, 8)
                    val mask = (0xff shl (8 - bits)) and 0xff
                    ((bytes[i].toInt() xor local[i].toInt()) and mask) == 0
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun discover(interfaces: List<InterfaceAddress>, remembered: String?): String? {
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 250
                val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
                interfaces.mapNotNullTo(targets) { it.broadcast }
                if (!remembered.isNullOrBlank() && onLocalSubnet(remembered, interfaces)) {
                    targets.add(InetAddress.getByName(remembered))
                }
                // Support the existing app discovery request and the firmware's
                // existing ESP device discovery request.
                for (magic in listOf("DISCOVER_ESP", "GEYSERMAN_DISCOVER")) {
                    val data = magic.toByteArray(Charsets.UTF_8)
                    for (target in targets) {
                        try {
                            socket.send(DatagramPacket(data, data.size, target, DISCOVERY_PORT))
                        } catch (e: Exception) {
                            Log.d(TAG, "Discovery send failed for ${target.hostAddress}: ${e.message}")
                        }
                    }
                }

                val deadline = SystemClock.elapsedRealtime() + 3000L
                val buffer = ByteArray(1024)
                while (SystemClock.elapsedRealtime() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                        val reply = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        Log.d(TAG, "UDP reply from ${packet.address.hostAddress}: ${reply.take(240)}")
                        val fields = reply.split(',', '|').map { it.trim() }
                        val id = fields.firstOrNull {
                            it.startsWith("device_id=", ignoreCase = true) ||
                                    it.startsWith("name=", ignoreCase = true)
                        }?.substringAfter('=')?.trim()
                        if (!ID.equals(id, ignoreCase = true)) continue
                        val advertisedPort = fields.firstOrNull { it.startsWith("port=", ignoreCase = true) }
                            ?.substringAfter('=')?.trim()?.toIntOrNull() ?: STATUS_PORT
                        if (advertisedPort != STATUS_PORT) continue
                        // Use the packet's real source address rather than a possibly
                        // stale IP contained in the announcement.
                        val ip = packet.address.hostAddress ?: continue
                        if (statusWorks(ip)) return ip
                    } catch (_: SocketTimeoutException) {
                        // Continue until discovery window expires.
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Discovery failed", e)
        }
        return null
    }

    /**
     * Scan at most 254 addresses per LAN, restricted to the private,
     * broadcast-capable interfaces of this device. For larger networks use
     * the local /24 as a conservative fallback. For smaller networks respect
     * their actual prefix. Never send switching or alert commands.
     */
    private fun scanLocalSubnet(interfaces: List<InterfaceAddress>): String? {
        val own = interfaces.mapNotNull { it.address.hostAddress }.toSet()
        val candidates = linkedSetOf<String>()
        for (ia in interfaces) {
            val ip = ia.address.address
            if (ip.size != 4 || !ia.address.isSiteLocalAddress || ia.broadcast == null) continue
            val actualPrefix = ia.networkPrefixLength.toInt()
            if (actualPrefix !in 1..30) continue
            val prefix = actualPrefix.coerceAtLeast(24)
            val last = ip[3].toInt() and 0xff
            val size = 1 shl (32 - prefix)
            val first = last and (0xff xor (size - 1))
            val base = (0..2).joinToString(".") { (ip[it].toInt() and 0xff).toString() }
            for (n in first + 1 until first + size - 1) {
                val candidate = "$base.$n"
                if (candidate !in own) candidates.add(candidate)
            }
            if (candidates.size >= 254) break
        }
        if (candidates.isEmpty()) {
            Log.w(TAG, "No private broadcast-capable IPv4 subnet available for TCP discovery")
            return null
        }

        val bounded = candidates.take(254)
        Log.i(TAG, "UDP discovery unavailable; checking ${bounded.size} local addresses on TCP $STATUS_PORT")
        val executor = Executors.newFixedThreadPool(24)
        return try {
            val tasks = bounded.map { candidate ->
                Callable<String?> {
                    if (statusWorks(candidate, 650, 1800, false)) candidate else null
                }
            }
            val results = executor.invokeAll(tasks, 18L, TimeUnit.SECONDS)
            if (results.any { it.isCancelled }) {
                Log.w(TAG, "TCP discovery timed out before checking the whole subnet")
                return null
            }
            val matches = results.mapNotNull { try { it.get() } catch (_: Exception) { null } }
                .distinct()
            when (matches.size) {
                1 -> matches.first()
                0 -> {
                    Log.w(TAG, "TCP discovery found no matching master STATUS response")
                    null
                }
                else -> {
                    Log.w(TAG, "Multiple master-compatible STATUS responses; refusing ambiguous selection")
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "TCP discovery failed", e)
            null
        } finally {
            executor.shutdownNow()
        }
    }

    // The ESP32-C6 master supplies six role states, unlike the field ESP8266.
    // This validates the expected protocol, not cryptographic device identity.
    fun isMasterStatus(reply: String): Boolean {
        val fields = reply.trim().split('|')
        return fields.size >= 8 && fields[0] == "STATUS" &&
            (1..6).all { i -> fields[i] == "ON$i" || fields[i] == "OFF$i" } &&
            fields[7].split(',').any { it.startsWith("TEMP1=") }
    }

    private fun statusWorks(
        candidate: String,
        connectTimeout: Int = 1500,
        readTimeout: Int = 2000,
        logFailure: Boolean = true
    ): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(candidate, STATUS_PORT), connectTimeout)
                socket.soTimeout = readTimeout
                val output = socket.getOutputStream()
                output.write("STATUS\r\n".toByteArray(Charsets.UTF_8))
                output.flush()
                val reply = socket.getInputStream().bufferedReader().readLine().orEmpty()
                isMasterStatus(reply)
            }
        } catch (e: Exception) {
            if (logFailure) Log.d(TAG, "STATUS probe failed for $candidate: ${e.message}")
            false
        }
    }
}
