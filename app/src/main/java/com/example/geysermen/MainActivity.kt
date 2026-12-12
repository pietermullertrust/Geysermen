package com.example.geysermen

import android.Manifest
import android.view.Menu
import android.view.MenuItem
//import android.view.View
import androidx.appcompat.widget.Toolbar
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.ProgressBar
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PrintWriter
import java.io.IOException
import java.util.TreeMap
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.io.File   // ✅ for LOG.TXT cache handling
import java.text.SimpleDateFormat
import java.util.*
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

class MainActivity : AppCompatActivity() {

    // --- Discovery config (match your ESP firmware) ---
    private val discoveryPort = 10200
    private val discoveryMagic = "DISCOVER_ESP"
    private val desiredDeviceId: String? = "GEYSERMAN-MASTER" // set to null to accept first device
    private lateinit var cacheProgressBar: ProgressBar

    // --- Your TCP/Alert service port on the ESP ---
    private val port = 9000
    private val port2 = 9001
    private val alertPort = 9002
    @Volatile private var pvSyncRunning = false
    @Volatile private var alertListenerRunning = false
    @Volatile private var pollRunning = false
    private val REQ_POST_NOTIFICATIONS = 1001

    // Will be updated by discovery / prefs
    private var masterIP: String = "154.66.153.194"

    private lateinit var layout: ConstraintLayout

    private lateinit var txtBAT: TextView
    private lateinit var txtSOC: TextView
    private lateinit var txtPV: TextView
    private lateinit var txtGrid: TextView
    private lateinit var txtLoad: TextView
    private lateinit var txtUPS: TextView
    private lateinit var txtTemp1: TextView
    private lateinit var txtTemp2: TextView
    private lateinit var txtDebug: TextView

    private lateinit var imgBatSoc: ImageView
    private lateinit var imgGeyser1Led: ImageView
    private lateinit var imgGeyser2Led: ImageView
    private lateinit var txtGeyser1: TextView
    private lateinit var txtGeyser2: TextView
    data class EspDevice(
        val ip: String,
        val port: Int,
        val model: String,
        val deviceId: String?,
        val role: String?
    )

    // --- LOG CACHE -----------------------------------------------------
    private fun loadCachedLog(): List<String> {
        val cacheFile = File(filesDir, "LOG.TXT")
        return if (cacheFile.exists()) cacheFile.readLines().filter { it.isNotBlank() && it.split(",").size >= 6 } else emptyList()
    }

    // --- LOG CACHE ---------------------------------------------------------
    private fun getLastCachedTimestamp(): String {
        val file = File(filesDir, "LOG.TXT")

        if (!file.exists() || file.length() == 0L) {
            return ""
        }

        val formatter = SimpleDateFormat(
            "yyyy-MM-dd HH:mm:ss",
            Locale.US
        )

        formatter.isLenient = false

        var newestDate: Date? = null
        var newestTimestamp = ""

        try {
            file.bufferedReader().useLines { lines ->
                lines.forEach { line ->

                    if (line.length < 19) {
                        return@forEach
                    }

                    val timestamp = line.substring(0, 19)

                    try {
                        val parsed = formatter.parse(timestamp)

                        if (
                            parsed != null &&
                            (newestDate == null || parsed.after(newestDate))
                        ) {
                            newestDate = parsed
                            newestTimestamp = timestamp
                        }

                    } catch (_: Exception) {
                        // Ignore malformed or non-data lines.
                    }
                }
            }

            Log.d(
                "FETCH_LOG",
                "Newest cached timestamp=$newestTimestamp"
            )

        } catch (e: Exception) {
            Log.e(
                "FETCH_LOG",
                "Failed to determine newest cached timestamp",
                e
            )
        }

        return newestTimestamp
    }

    private fun startWatchdogService() {
        val intent = Intent(this, WatchdogService::class.java).apply {
            putExtra("MASTER_IP", masterIP)
        }

        Log.d("MainActivity", "Starting WatchdogService with MASTER_IP=$masterIP")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun startAlertListener() {
        if (alertListenerRunning) return
        alertListenerRunning = true

        Thread {
            while (alertListenerRunning) {
                try {
                    val socket = Socket()
                    socket.connect(InetSocketAddress(masterIP, alertPort), 5000)

                    val reader = socket.getInputStream().bufferedReader()

                    while (alertListenerRunning && !socket.isClosed) {
                        val line = reader.readLine() ?: break
                        handleWatchdogMessage(line)
                    }

                    socket.close()
                } catch (e: Exception) {
                    runOnUiThread {
                        txtDebug.text = "ALERT listener error: ${e.message}"
                    }
                    Thread.sleep(3000)
                }
            }
        }.start()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "watchdog_alerts",
                "Watchdog Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts from ESP32 watchdog"
            }

            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun showNotification(title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                txtDebug.text = "Notification permission not granted"
                return
            }
        }

        val builder = NotificationCompat.Builder(this, "watchdog_alerts")
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        NotificationManagerCompat.from(this)
            .notify(System.currentTimeMillis().toInt(), builder.build())
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
            }
        }
    }

    private fun handleWatchdogMessage(line: String) {
        val p = line.split("|")
        if (p.size < 6) return

        val type = p[0]      // ALERT / RECOVERY
        val source = p[1]    // WATCHDOG
        val device = p[2]
        val ip = p[3]
        val event = p[4]
        val count = p[5]

        val title = if (type == "ALERT") "Watchdog Alert" else "Watchdog Recovery"
        val body = "$device ($ip) - $event"

        runOnUiThread {
            txtDebug.text = line
        }

        showNotification(title, body)
    }

    private fun appendNewLogData(
        newLines: List<String>,
        onProgress: ((Int, String) -> Unit)? = null
    ) {
        if (newLines.isEmpty()) {
            return
        }

        val logFile = File(filesDir, "LOG.TXT")
        val tempFile = File(filesDir, "LOG_TEMP.TXT")

        try {
            val records = java.util.TreeMap<String, String>()

            onProgress?.invoke(
                72,
                "Reading existing cache..."
            )

            // ---------------------------------------------------------
            // Load existing cache
            // ---------------------------------------------------------
            if (logFile.exists()) {
                var existingRead = 0

                logFile.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val cleanLine = line.trim()

                        if (cleanLine.length >= 19) {
                            val timestamp = cleanLine.substring(0, 19)

                            if (
                                timestamp.matches(
                                    Regex(
                                        """\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}"""
                                    )
                                )
                            ) {
                                records[timestamp] = cleanLine
                            }
                        }

                        existingRead++

                        if (existingRead % 10000 == 0) {
                            onProgress?.invoke(
                                75,
                                "Reading cache: $existingRead records"
                            )
                        }
                    }
                }
            }

            val existingCount = records.size

            onProgress?.invoke(
                80,
                "Merging ${newLines.size} new records..."
            )

            // ---------------------------------------------------------
            // Add newly downloaded records
            // ---------------------------------------------------------
            newLines.forEachIndexed { index, line ->
                val cleanLine = line.trim()

                if (cleanLine.length >= 19) {
                    val timestamp = cleanLine.substring(0, 19)

                    if (
                        timestamp.matches(
                            Regex(
                                """\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}"""
                            )
                        )
                    ) {
                        records[timestamp] = cleanLine
                    }
                }

                if (
                    index > 0 &&
                    index % 5000 == 0 &&
                    newLines.isNotEmpty()
                ) {
                    val mergeProgress =
                        80 +
                                (
                                        (index.toDouble() / newLines.size.toDouble()) *
                                                8.0
                                        ).toInt()

                    onProgress?.invoke(
                        mergeProgress.coerceAtMost(88),
                        "Merging records: $index/${newLines.size}"
                    )
                }
            }

            onProgress?.invoke(
                90,
                "Writing sorted cache..."
            )

            // ---------------------------------------------------------
            // Write sorted data to temporary file
            // ---------------------------------------------------------
            tempFile.bufferedWriter().use { writer ->
                val totalRecords = records.size
                var written = 0

                records.values.forEach { record ->
                    writer.write(record)
                    writer.newLine()

                    written++

                    if (
                        written % 10000 == 0 &&
                        totalRecords > 0
                    ) {
                        val writeProgress =
                            90 +
                                    (
                                            (written.toDouble() /
                                                    totalRecords.toDouble()) *
                                                    8.0
                                            ).toInt()

                        onProgress?.invoke(
                            writeProgress.coerceAtMost(98),
                            "Writing cache: $written/$totalRecords"
                        )
                    }
                }
            }

            onProgress?.invoke(
                99,
                "Finalising cache..."
            )

            // ---------------------------------------------------------
            // Safely replace LOG.TXT
            // ---------------------------------------------------------
            if (logFile.exists() && !logFile.delete()) {
                throw IOException(
                    "Could not delete old LOG.TXT"
                )
            }

            if (!tempFile.renameTo(logFile)) {
                tempFile.copyTo(
                    target = logFile,
                    overwrite = true
                )

                tempFile.delete()
            }

            val addedCount = records.size - existingCount

            Log.d(
                "FETCH_LOG",
                "Cache updated: existing=$existingCount, " +
                        "received=${newLines.size}, " +
                        "added=$addedCount, " +
                        "total=${records.size}"
            )

            if (records.isNotEmpty()) {
                Log.d(
                    "FETCH_LOG",
                    "Cache range: " +
                            "${records.firstKey()} to ${records.lastKey()}"
                )
            }

            onProgress?.invoke(
                100,
                "Cache ready"
            )

        } catch (e: Exception) {
            Log.e(
                "FETCH_LOG",
                "Failed to merge and sort LOG.TXT",
                e
            )

            tempFile.delete()
            throw e
        }
    }

    private fun clearCache() {
        val cacheFile = File(filesDir, "LOG.TXT")
        if (cacheFile.exists()) cacheFile.delete()
    }

    // -------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        cacheProgressBar = findViewById(R.id.cacheProgressBar)

        //val loggedIn = ThingHomeSdk.getUserInstance().isLogin()
        //Log.i("TUYA", "Logged in = $loggedIn")

        //val user = ThingHomeSdk.getUserInstance().user
        //Log.i("TUYA", "UID=${user?.uid}")
        //Log.i("TUYA", "EMAIL=${user?.username}")



        createNotificationChannel()
        requestNotificationPermissionIfNeeded()

        val toolbar = findViewById<Toolbar>(R.id.mainToolbar)
        setSupportActionBar(toolbar)
        // Read ESP12F STATUS
        //requestStatusFromEsp()

        // Initialize views & listeners
        initViewsAndListeners()

        // IMPORTANT: do not start cache sync or watchdog yet.
        // We first determine whether the ESP32 is reachable on the local LAN.

        createNotificationChannel()
        //startAlertListener()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
        }

        // ✅ Example: load cached log & get last timestamp
        val cachedLines = loadCachedLog()
        val lastTimestamp = getLastCachedTimestamp()
        Log.d("CACHE", "Loaded ${cachedLines.size} cached log lines, last timestamp: $lastTimestamp")

        // Select the correct master endpoint BEFORE starting cache sync,
        // watchdog or STATUS polling.  On the home LAN we use the ESP32's
        // local 10.0.0.x address.  Away from home we fall back to the
        // public Internet address and the router's port forwarding.
        Thread {
            // Select the working endpoint before starting any network work.
            autoDiscover()
            Log.i("MainActivity", "Master selected: $masterIP:$port")

            // All three now use the same selected endpoint.
            startWatchdogService()
            createLogFileIfNeeded()
            runOnUiThread { startPolling() }
        }.start()
    }

    override fun onDestroy() {
        pollRunning = false
        alertListenerRunning = false
        super.onDestroy()
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        println("DEBUG: onCreateOptionsMenu CALLED")
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_setup -> {
                startActivity(Intent(this, SetupActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ----------------- Discovery -----------------

    //private fun autoDiscover() {
    //    val prefs = getSharedPreferences("geysermen", MODE_PRIVATE)
    //    val lastIp = prefs.getString("last_master_ip", null)

    // 1) UDP broadcast (fast, ~1–1.5s window)
    //    val found = discover(windowMs = 1500L)

    //    val chosen = when {
    //        desiredDeviceId != null ->
    //            found.firstOrNull { it.deviceId?.equals(desiredDeviceId, ignoreCase = true) == true }
    //        else ->
    //            found.firstOrNull()
    //    }

    //    masterIP = when {
    //        chosen != null -> {
    //            val ip = chosen.ip
    //            prefs.edit().putString("last_master_ip", ip).apply()
    //            postDebug("✅ Discovered: ${chosen.deviceId ?: chosen.model} @ $ip:${chosen.port}")
    //            ip
    //        }
    //        lastIp != null -> {
    //            postDebug("ℹ️ Using last-known IP: $lastIp")
    //            lastIp
    //        }
    //        else -> {
    //            postDebug("⚠️ Discovery failed — using default $masterIP")
    //            masterIP // keep default
    //        }
    //    }
    //}

    private fun canReachMaster(ip: String, timeoutMs: Int = 1500): Boolean {
        if (ip.isBlank()) return false
        return try {
            Socket().use { socket ->
                socket.soTimeout = timeoutMs
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                val os = socket.getOutputStream()
                os.write("STATUS\n".toByteArray())
                os.flush()
                val reply = socket.getInputStream().bufferedReader().readLine()?.trim().orEmpty()
                reply.startsWith("STATUS|")
            }
        } catch (e: Exception) {
            Log.d("DISCOVERY", "Probe failed for $ip: ${e.message}")
            false
        }
    }

    private fun autoDiscover() {
        val prefs = getSharedPreferences("geysermen", MODE_PRIVATE)
        val publicIp = "154.66.153.194"

        // 1) First probe the known master LAN address directly.
        // Huawei/Android can suppress UDP broadcast discovery, but direct TCP still works.
        val knownLanIp = "10.0.0.23"
        if (canReachMaster(knownLanIp, 2000)) {
            masterIP = knownLanIp
            prefs.edit()
                .putString("last_lan_master_ip", masterIP)
                .putString("last_master_ip", masterIP)
                .apply()
            Log.i("DISCOVERY", "Using known LOCAL master $masterIP:$port")
            postDebug("🏠 Using local master: $masterIP:$port")
            return
        }

        // Then try the last LAN address that previously answered STATUS.
        val rememberedLanIp = prefs.getString("last_lan_master_ip", null)
        if (!rememberedLanIp.isNullOrBlank() &&
            rememberedLanIp != publicIp &&
            rememberedLanIp != knownLanIp &&
            canReachMaster(rememberedLanIp, 1500)
        ) {
            masterIP = rememberedLanIp
            prefs.edit().putString("last_master_ip", masterIP).apply()
            Log.i("DISCOVERY", "Using remembered LOCAL master $masterIP:$port")
            postDebug("🏠 Using local master: $masterIP:$port")
            return
        }

        // 2) Try UDP discovery, but verify the result with a real STATUS request.
        postDebug("🔍 Looking for GEYSERMAN-MASTER on local network...")
        val found = discover(windowMs = 2500L)
        val candidates = if (desiredDeviceId != null) {
            found.filter { it.deviceId?.equals(desiredDeviceId, ignoreCase = true) == true }
        } else found

        val chosen = candidates.firstOrNull { canReachMaster(it.ip) }
        if (chosen != null) {
            masterIP = chosen.ip
            prefs.edit()
                .putString("last_lan_master_ip", masterIP)
                .putString("last_master_ip", masterIP)
                .apply()
            Log.i("DISCOVERY", "Using discovered LOCAL master $masterIP:${chosen.port}")
            postDebug("🏠 GEYSERMAN-MASTER found locally: $masterIP:${chosen.port}")
            return
        }

        // 3) Local access unavailable: use public address.
        masterIP = publicIp
        prefs.edit().putString("last_master_ip", masterIP).apply()
        Log.i("DISCOVERY", "Using REMOTE master $masterIP:$port")
        postDebug("🌍 Local master unavailable - using Internet IP: $masterIP:$port")
    }

    private fun discover(windowMs: Long = 1200L): List<EspDevice> {
        val found = mutableListOf<EspDevice>()
        var socket: DatagramSocket? = null

        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 250
                bind(InetSocketAddress(0))
            }

            val broadcast = InetAddress.getByName("255.255.255.255")
            val out = DatagramPacket(discoveryMagic.toByteArray(), discoveryMagic.length, broadcast, discoveryPort)
            socket.send(out)

            val start = System.currentTimeMillis()
            val buf = ByteArray(512)

            while (System.currentTimeMillis() - start < windowMs) {
                val inPkt = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(inPkt)
                    val s = String(inPkt.data, 0, inPkt.length).trim()
                    parseReply(s)?.let { dev ->
                        val ip = if (dev.ip.isBlank()) inPkt.address.hostAddress else dev.ip
                        found.add(dev.copy(ip = ip))
                    }
                } catch (_: SocketTimeoutException) {
                    // keep listening until window expires
                }
            }
        } catch (e: Exception) {
            postDebug("❌ Discovery error: ${e.message}")
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }

        return found
    }

    private fun showCacheProgressIndeterminate(message: String) {
        runOnUiThread {
            cacheProgressBar.visibility = View.VISIBLE
            cacheProgressBar.isIndeterminate = true

            txtDebug.text = message
        }
    }

    private fun showCacheProgress(
        progress: Int,
        message: String
    ) {
        runOnUiThread {
            cacheProgressBar.visibility = View.VISIBLE
            cacheProgressBar.isIndeterminate = false
            cacheProgressBar.progress = progress.coerceIn(0, 100)

            txtDebug.text = message
        }
    }

    private fun hideCacheProgress(message: String? = null) {
        runOnUiThread {
            cacheProgressBar.visibility = View.GONE
            cacheProgressBar.progress = 0
            cacheProgressBar.isIndeterminate = true

            if (message != null) {
                txtDebug.text = message
            }
        }
    }

    private fun parseReply(s: String): EspDevice? {
        // Accept either:
        //  A) "ESP32,device_id=GEYSERMAN-MASTER,ip=10.0.0.23,port=9000"
        //  B) "ESP32,10.0.0.23,9000"
        val parts = s.split(',').map { it.trim() }
        if (parts.isEmpty()) return null

        val model = parts.firstOrNull()?.uppercase() ?: "ESP32"
        var ip = ""
        var portLocal = port // default to your TCP port
        var deviceId: String? = null
        var role: String? = null

        for (p in parts.drop(1)) {
            when {
                p.startsWith("ip=") -> ip = p.substringAfter("ip=").trim()
                p.startsWith("port=") -> portLocal = p.substringAfter("port=").trim().toIntOrNull() ?: portLocal
                p.startsWith("device_id=") -> deviceId = p.substringAfter("device_id=").trim()
                p.startsWith("role=") -> role = p.substringAfter("role=").trim()
                // minimal CSV fallback
                ip.isBlank() && Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(p) -> ip = p
                p.toIntOrNull() != null -> portLocal = p.toInt()
            }
        }

        return if (ip.isNotBlank()) EspDevice(ip, portLocal, model, deviceId, role) else null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initViewsAndListeners() {
        findViewById<View>(R.id.invisibleZone).setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                startActivity(Intent(this, NewPageActivity::class.java)); true
            } else false
        }

        findViewById<View>(R.id.invisibleZone1).setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                startActivity(Intent(this, NewPageActivity1::class.java)); true
            } else false
        }

        findViewById<View>(R.id.invisibleZone2).setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                startActivity(Intent(this, NewPageActivityBattery::class.java)); true
            } else false
        }

        findViewById<View>(R.id.invisibleZone3).setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                startActivity(Intent(this, NewPageActivityGeyser::class.java)); true
            } else false
        }

        findViewById<View>(R.id.invisibleZone4).setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                startActivity(Intent(this, NewPageActivityInverter::class.java)); true
            } else false
        }

        txtBAT = findViewById(R.id.txtBAT)
        txtSOC = findViewById(R.id.txtSOC)
        txtPV = findViewById(R.id.txtPV)
        txtGrid = findViewById(R.id.txtGrid)
        txtLoad = findViewById(R.id.txtLoad)
        txtUPS = findViewById(R.id.txtUPS)
        txtTemp1 = findViewById(R.id.txtTemp1)
        txtTemp2 = findViewById(R.id.txtTemp2)
        txtDebug = findViewById(R.id.txtDebug)
        imgBatSoc = findViewById(R.id.imgBatSoc)
        imgGeyser1Led = findViewById(R.id.imgGeyser1Led)
        imgGeyser2Led = findViewById(R.id.imgGeyser2Led)
        txtGeyser1 = findViewById(R.id.txtGeyser1Status)
        txtGeyser2 = findViewById(R.id.txtGeyser2Status)

    }

    private fun startPolling() {
        if (pollRunning) return
        pollRunning = true

        val handler = Handler(Looper.getMainLooper())

        handler.post(object : Runnable {
            override fun run() {
                Thread {
                    try {
                        fetchStatus()
                    } finally {
                        if (pollRunning) {
                            handler.postDelayed(this, 5000)
                        }
                    }
                }.start()
            }
        })
    }

    @SuppressLint("SetTextI18n")
    private fun fetchStatus() {
        if (pvSyncRunning) return
        try {
            Socket().use { socket ->
                socket.soTimeout = 120000
                socket.connect(InetSocketAddress(masterIP, port), 2000)

                val os = socket.getOutputStream()
                os.write("STATUS\n".toByteArray())
                os.flush()

                val response = socket
                    .getInputStream()
                    .bufferedReader()
                    .readLine()
                    ?.trim()
                    ?: ""

                if (response.isEmpty()) {
                    runOnUiThread {
                        txtDebug.text = "⚠️ Empty STATUS response"
                    }
                    return
                }

                // Ignore log messages here
                if (response.startsWith("LOG|")) {
                    val logLines = response.split("\n")
                        .map { it.removePrefix("LOG|").trim() }
                        .filter { it.matches(Regex("""\d{4}-\d{2}-\d{2}.*""")) }

                    appendNewLogData(logLines)

                    runOnUiThread {
                        txtDebug.text = "📥 LOG update received: ${logLines.size} lines"
                    }
                    return
                }

                // Ignore PV log messages here
                if (response.startsWith("PV_LOG|")) {
                    runOnUiThread {
                        txtDebug.text = "PV_LOG received — ignored in MainActivity."
                    }
                    return
                }

                // Expected format:
                // STATUS|ON1|OFF2|BAT=2955,SOC=97,PV=1540,...
                val cleanResponse = if (response.startsWith("STATUS|")) {
                    val parts = response.split('|')
                    val firstData = parts.indexOfFirst { it.contains("=") }

                    if (firstData >= 0)
                        parts.drop(firstData).joinToString("|")
                    else
                        ""
                } else {
                    response
                }

                val map = cleanResponse.split(",")
                    .mapNotNull { item ->
                        val parts = item.split("=", limit = 2)
                        if (parts.size == 2) {
                            parts[0].trim().uppercase() to parts[1].trim()
                        } else {
                            null
                        }
                    }
                    .toMap()

                runOnUiThread {
                    txtDebug.text = "📥 STATUS: $response"

                    txtBAT.text = " ${map["BAT"] ?: "--"}W"
                    txtSOC.text = " ${map["SOC"] ?: "--"}%"
                    txtPV.text = " ${map["PV"] ?: "--"} W"
                    txtGrid.text = " ${map["GRID"] ?: "--"} W"
                    txtUPS.text = " UPS:${map["UPS"] ?: "--"} W"
                    txtLoad.text = " Load:${map["LOAD"] ?: "--"} W"
                    txtTemp1.text = "1: ${map["TEMP1"] ?: "--"}°C"
                    txtTemp2.text = "2: ${map["TEMP2"] ?: "--"}°C"

                    val soc = map["SOC"]?.toFloatOrNull() ?: -100f
                    val batLevel = when {
                        soc >= 100f -> 5
                        soc >= 95f -> 4
                        soc >= 75f -> 3
                        soc >= 50f -> 2
                        soc >= 25f -> 1
                        soc >= 0f -> 0
                        else -> 0
                    }

                    val resId = when (batLevel) {
                        0 -> R.drawable.bat_00
                        1 -> R.drawable.bat_01
                        2 -> R.drawable.bat_02
                        3 -> R.drawable.bat_03
                        4 -> R.drawable.bat_04
                        5 -> R.drawable.bat_05
                        else -> R.drawable.bat_00
                    }

                    imgBatSoc.setImageResource(resId)

                    updateGeyserStatus(response)

                    map["RSSI"]?.toIntOrNull()?.let { rssi ->
                        val wifiImage = when {
                            rssi > -60 -> R.drawable.wifi_3
                            rssi > -70 -> R.drawable.wifi_2
                            rssi > -80 -> R.drawable.wifi_1
                            rssi > -90 -> R.drawable.wifi_0
                            else -> R.drawable.wifi_0
                        }
                        findViewById<ImageView>(R.id.imageViewWifi).setImageResource(wifiImage)
                    }
                }
            }

        } catch (e: Exception) {
            runOnUiThread {
                txtDebug.text = "⚠️ STATUS fetch failed: ${e.message} (IP=$masterIP)"
            }
        }
    }


    private fun updateGeyserStatus(status: String) {

        val parts =
            status
                .trim()
                .uppercase()
                .split("|")

        val geyser1On = parts.contains("ON1")
        val geyser2On = parts.contains("ON2")

        imgGeyser1Led.setImageResource(
            if (geyser1On)
                R.drawable.led_green
            else
                R.drawable.led_white
        )

        imgGeyser2Led.setImageResource(
            if (geyser2On)
                R.drawable.led_green
            else
                R.drawable.led_white
        )

        txtGeyser1.text =
            "Geyser 1 ${if (geyser1On) "ON" else "OFF"}"

        txtGeyser2.text =
            "Geyser 2 ${if (geyser2On) "ON" else "OFF"}"
    }


    /** Create LOG.TXT if missing, then fetch logs from ESP. */
    private fun createLogFileIfNeeded() {
        Thread {
            try {
                val logFile = File(filesDir, "LOG.TXT")

                if (!logFile.exists()) {
                    logFile.createNewFile()
                    Log.i("GeyserMen", "✅ LOG.TXT created at ${logFile.absolutePath}")

                    // 🟢 Write a dummy first log line dated 4 months ago
                    val cal = Calendar.getInstance()
                    cal.add(Calendar.MONTH, -4)
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    val oldDate = fmt.format(cal.time)
                    val dummyLine = "$oldDate,PV=0,GRID=0,BAT=0,SOC=0,TEMP=0.0C"
                    logFile.writeText("$dummyLine\n")
                    Log.i("GeyserMen", "📄 Dummy first log line added: $dummyLine")
                }


                // ✅ Simply call your existing fetch function
                Log.i("GeyserMen", "📡 Syncing ESP log data via fetchPvLogOnce()...")
                fetchPvLogOnce()

            } catch (e: Exception) {
                Log.e("GeyserMen", "❌ createLogFileIfNeeded() failed: ${e.message}", e)
            }
        }.start()
    }

    @SuppressLint("NewApi")
    private fun fetchPvLogOnce() {
        if (pvSyncRunning) {
            Log.w("FETCH_LOG", "Fetch already running")
            return
        }

        pvSyncRunning = true
        showCacheProgressIndeterminate("Loading historical data...")

        // The ESP can take a long time to search a very large SD-card log when
        // GET_PV_LOG FROM=... is used.  More importantly, a phone/Wi-Fi link can
        // time out after some records have already arrived.  The old code threw
        // those received records away because newLines lived inside the try block.
        //
        // This version keeps every valid record already received, writes partial
        // batches to the cache on timeout, and retries from the newest cached
        // timestamp.  That lets a slower physical phone catch up in pieces instead
        // of having to complete the entire transfer in one TCP session.
        val maxAttempts = 4
        var attempt = 0
        var totalAddedThisSync = 0
        var finishedNormally = false
        var lastProblem: String? = null

        try {
            while (attempt < maxAttempts && !finishedNormally) {
                attempt++

                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                    isLenient = false
                }

                val cal = Calendar.getInstance()
                cal.add(Calendar.DAY_OF_YEAR, -21)
                val threeWeeksAgo = cal.time
                var fromDate = fmt.format(threeWeeksAgo)

                val lastTs = getLastCachedTimestamp()
                if (lastTs.isNotBlank()) {
                    try {
                        val lastDate = fmt.parse(lastTs)
                        if (lastDate != null && lastDate.after(threeWeeksAgo)) {
                            // Start one second after the newest cache record so the
                            // same line is not requested over and over.
                            fromDate = fmt.format(Date(lastDate.time + 1000L))
                        }
                    } catch (e: Exception) {
                        Log.w("FETCH_LOG", "Invalid cached timestamp: $lastTs", e)
                    }
                }

                val cmd = "GET_PV_LOG FROM=$fromDate"
                val newLines = mutableListOf<String>()
                var receivedEndMarker = false
                var receivedBeginMarker = false

                Log.d("FETCH_LOG", "Attempt $attempt/$maxAttempts request: $cmd")
                showCacheProgressIndeterminate(
                    if (attempt == 1) "Receiving historical data..."
                    else "Continuing cache sync (attempt $attempt/$maxAttempts)..."
                )

                try {
                    Socket().use { socket ->
                        // A large ESP SD-card search can legitimately take longer
                        // than two minutes before/while returning data.
                        socket.soTimeout = 300000
                        socket.keepAlive = true
                        socket.tcpNoDelay = true

                        socket.connect(
                            InetSocketAddress(masterIP, port),
                            5000
                        )

                        val writer = PrintWriter(socket.getOutputStream(), true)
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                        writer.println(cmd)
                        writer.flush()

                        while (true) {
                            val receivedLine = reader.readLine()

                            if (receivedLine == null) {
                                Log.w(
                                    "FETCH_LOG",
                                    "Socket closed before PV_LOG|END; received=${newLines.size}"
                                )
                                lastProblem = "Connection closed before transfer completed"
                                break
                            }

                            val trimmed = receivedLine.trim()

                            if (trimmed == "PV_LOG|BEGIN") {
                                receivedBeginMarker = true
                                Log.d("FETCH_LOG", "Received PV_LOG|BEGIN")
                                continue
                            }

                            if (trimmed == "PV_LOG|END") {
                                receivedEndMarker = true
                                Log.d(
                                    "FETCH_LOG",
                                    "Received PV_LOG|END; records=${newLines.size}"
                                )
                                break
                            }

                            if (
                                !trimmed.startsWith("PV_LOG|") &&
                                !trimmed.startsWith("LOG|")
                            ) {
                                continue
                            }

                            val raw = trimmed
                                .removePrefix("PV_LOG|")
                                .removePrefix("LOG|")
                                .trim()

                            if (
                                raw.matches(
                                    Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}.*""")
                                )
                            ) {
                                newLines.add(raw)

                                if (newLines.size % 500 == 0) {
                                    Log.d(
                                        "FETCH_LOG",
                                        "Attempt $attempt received ${newLines.size} records; " +
                                                "last=${raw.take(19)}"
                                    )
                                    runOnUiThread {
                                        txtDebug.text =
                                            "Loading cache: ${newLines.size} records received " +
                                                    "(attempt $attempt/$maxAttempts)"
                                    }
                                }
                            }
                        }
                    }
                } catch (e: SocketTimeoutException) {
                    lastProblem = "PV log receive timeout"
                    Log.w(
                        "FETCH_LOG",
                        "Attempt $attempt timed out after receiving ${newLines.size} records",
                        e
                    )
                }

                // CRITICAL FIX: never discard good records just because the END
                // marker was not received.  Persist the partial batch first.
                if (newLines.isNotEmpty()) {
                    showCacheProgress(
                        70,
                        "Saving ${newLines.size} received records..."
                    )

                    appendNewLogData(newLines) { progress, message ->
                        showCacheProgress(progress, message)
                    }

                    totalAddedThisSync += newLines.size

                    Log.d(
                        "FETCH_LOG",
                        "Saved attempt $attempt: first=${newLines.firstOrNull()} " +
                                "last=${newLines.lastOrNull()} end=$receivedEndMarker"
                    )
                }

                if (receivedEndMarker) {
                    finishedNormally = true
                    if (newLines.isEmpty()) {
                        hideCacheProgress("ℹ️ Cache already up to date")
                    } else {
                        hideCacheProgress("📥 Synced $totalAddedThisSync records")
                    }
                    break
                }

                // If no BEGIN and no data were received, repeating the same request
                // immediately is unlikely to help.  Leave the current cache intact.
                if (!receivedBeginMarker && newLines.isEmpty()) {
                    Log.w(
                        "FETCH_LOG",
                        "No PV_LOG data received on attempt $attempt; stopping retries"
                    )
                    break
                }

                // We got at least some records but the connection ended/timed out.
                // The next loop recomputes FROM from the newly saved last timestamp.
                if (attempt < maxAttempts) {
                    Log.i(
                        "FETCH_LOG",
                        "Partial transfer saved; retrying from newest cached timestamp"
                    )
                    try {
                        Thread.sleep(750)
                    } catch (_: InterruptedException) {
                    }
                }
            }

            if (!finishedNormally) {
                val newest = getLastCachedTimestamp()
                val detail = lastProblem ?: "Transfer ended before PV_LOG|END"
                hideCacheProgress(
                    if (totalAddedThisSync > 0) {
                        "📥 Cache advanced to $newest; sync will continue next time"
                    } else {
                        "⚠️ $detail"
                    }
                )
            }

        } catch (e: Exception) {
            Log.e("FETCH_LOG", "GET_PV_LOG error", e)
            hideCacheProgress("⚠️ GET_PV_LOG error: ${e.message}")

        } finally {
            pvSyncRunning = false
            Log.d(
                "FETCH_LOG",
                "Fetch task ended; finished=$finishedNormally, received=$totalAddedThisSync, " +
                        "last=${getLastCachedTimestamp()}"
            )
        }
    }

    private fun sendCommand(command: String) {
        Thread {
            try {
                val cmd = if (command.endsWith("\n")) command else "$command\n"

                Log.d("TCP_SEND", "Sending command: $cmd to $masterIP:$port")

                Socket().use { socket ->
                    socket.soTimeout = 3000
                    socket.connect(InetSocketAddress(masterIP, port), 2000)

                    val os: OutputStream = socket.getOutputStream()
                    os.write(cmd.toByteArray())
                    os.flush()
                }

                runOnUiThread {
                    txtDebug.text = "📤 Sent: ${cmd.trim()} → $masterIP"
                }

            } catch (e: Exception) {
                Log.e("TCP_SEND", "Send error", e)

                runOnUiThread {
                    txtDebug.text = "❌ Send error: ${e.message} (IP=$masterIP)"
                }
            }
        }.start()
    }

    // Convenience to safely post to the debug TextView from background threads
    private fun postDebug(msg: String) {
        runOnUiThread { findViewById<TextView>(R.id.txtDebug).text = msg }
        Log.d("MainActivity", msg)
    }
}