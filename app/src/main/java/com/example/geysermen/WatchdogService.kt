package com.example.geysermen

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

class WatchdogService : Service() {

    companion object {
        private const val TAG = "WatchdogService"
        private const val CHANNEL_ID = "watchdog_service"
        private const val ALERT_CHANNEL_ID = "watchdog_alerts"
        private const val FOREGROUND_ID = 100
    }

    private val alertPort = 9002
    private val statusPort = 9000

    @Volatile
    private var alertListenerRunning = false

    @Volatile
    private var temperatureMonitorRunning = false

    private var geyser1AlarmLatched = false
    private var geyser2AlarmLatched = false

    private val alarmPrefsName = "geyser_temperature_alarms"
    private val alarmHysteresisC = 2.0f

    private val masterIP: String
        get() = MasterDiscovery.host.orEmpty()

    @Volatile private var activeAlertSocket: Socket? = null

    override fun onCreate() {
        super.onCreate()
        createServiceChannel()
        createAlertChannel()
        startForeground(FOREGROUND_ID, buildForegroundNotification("Watchdog listener running"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The shared resolver also works after START_STICKY restarts without an Intent.
        Log.d(TAG, "Service started; current master=$masterIP")

        if (!alertListenerRunning) {
            startAlertListener()
        }

        if (!temperatureMonitorRunning) {
            startTemperatureMonitor()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        alertListenerRunning = false
        temperatureMonitorRunning = false
        try { activeAlertSocket?.close() } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAlertListener() {
        if (alertListenerRunning) return
        alertListenerRunning = true

        Thread {
            while (alertListenerRunning) {
                var socket: Socket? = null
                var reader: BufferedReader? = null
                var attemptedHost: String? = null

                try {
                    val endpoint = MasterDiscovery.requireHost(this)
                    attemptedHost = endpoint
                    Log.d(TAG, "Connecting to $endpoint:$alertPort")

                    socket = Socket()
                    activeAlertSocket = socket
                    if (!alertListenerRunning) break
                    socket.keepAlive = true
                    // Firmware sends KEEPALIVE every 5 seconds.
                    socket.soTimeout = 20000
                    socket.connect(InetSocketAddress(endpoint, alertPort), 5000)

                    Log.d(TAG, "Connected to alert server")


                    reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                    while (alertListenerRunning) {
                        val line = reader.readLine()

                        if (line == null) {
                            Log.w(TAG, "Alert socket closed by server")
                            break
                        }

                        if (MasterDiscovery.host != endpoint) {
                            Log.i(TAG, "Master changed; reconnecting alert socket")
                            break
                        }
                        Log.d(TAG, "Received line: $line")

                        if (line.startsWith("ALERT_SERVER_CONNECTED")) {
                            continue
                        }

                        if (line.startsWith("KEEPALIVE|")) {
                            continue
                        }

                        handleWatchdogMessage(line)
                        Log.d(TAG, "Received raw: $line")
                    }
                } catch (e: java.net.SocketTimeoutException) {
                    Log.w(TAG, "Alert heartbeat timeout - rediscovering master")
                } catch (e: Exception) {
                    Log.e(TAG, "Alert listener error: ${e.message}", e)
                } finally {
                    try { socket?.close() } catch (_: Exception) {}
                    try { reader?.close() } catch (_: Exception) {}
                    activeAlertSocket = null
                }

                if (alertListenerRunning) {
                    MasterDiscovery.resolve(this, attemptedHost)
                    Log.d(TAG, "Reconnecting alert socket in 5 seconds...")
                    try { Thread.sleep(5000) } catch (_: InterruptedException) {}
                }
            }
        }.start()
    }


    private fun startTemperatureMonitor() {
        if (temperatureMonitorRunning) return
        temperatureMonitorRunning = true

        Thread {
            while (temperatureMonitorRunning) {
                try {
                    val status = readMasterStatus()
                    if (status.isNotBlank()) {
                        checkTemperatureAlarms(status)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Temperature monitor error: ${e.message}")
                }

                try {
                    Thread.sleep(5000)
                } catch (_: InterruptedException) {
                }
            }
        }.start()
    }

    private fun readMasterStatus(): String {
        var attemptedHost: String? = null
        return try {
            val endpoint = MasterDiscovery.requireHost(this)
            attemptedHost = endpoint
            Socket().use { socket ->
                socket.soTimeout = 5000
                socket.connect(InetSocketAddress(endpoint, statusPort), 3000)

                val writer = java.io.PrintWriter(socket.getOutputStream(), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))

                writer.println("STATUS")
                writer.flush()

                reader.readLine()?.trim().orEmpty().also {
                    if (it.isBlank() && temperatureMonitorRunning) {
                        MasterDiscovery.resolve(this, attemptedHost)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "STATUS read failed from $masterIP:$statusPort: ${e.message}")
            if (temperatureMonitorRunning) MasterDiscovery.resolve(this, attemptedHost)
            ""
        }
    }

    private fun checkTemperatureAlarms(status: String) {
        if (!status.startsWith("STATUS|", ignoreCase = true)) return

        val data = status
            .split('|')
            .dropWhile { !it.contains("=") }
            .joinToString("|")

        val values = data
            .split(",")
            .mapNotNull { item ->
                val kv = item.split("=", limit = 2)
                if (kv.size == 2) {
                    kv[0].trim().uppercase() to kv[1].trim()
                } else {
                    null
                }
            }
            .toMap()

        val temp1 = values["TEMP1"]?.removeSuffix("C")?.removeSuffix("°")?.toFloatOrNull()
        val temp2 = values["TEMP2"]?.removeSuffix("C")?.removeSuffix("°")?.toFloatOrNull()

        val prefs = getSharedPreferences(alarmPrefsName, MODE_PRIVATE)

        val alarm1Enabled = prefs.getBoolean("geyser1_alarm_enabled", false)
        val alarm2Enabled = prefs.getBoolean("geyser2_alarm_enabled", false)
        val alarm1Temp = prefs.getFloat("geyser1_alarm_temp", 55.0f)
        val alarm2Temp = prefs.getFloat("geyser2_alarm_temp", 55.0f)

        if (!alarm1Enabled) {
            geyser1AlarmLatched = false
        } else if (temp1 != null) {
            if (!geyser1AlarmLatched && temp1 >= alarm1Temp) {
                geyser1AlarmLatched = true
                showNotification(
                    "Geyser 1 Temperature",
                    "Geyser 1 has reached ${formatTemp(temp1)} °C (alarm ${formatTemp(alarm1Temp)} °C)"
                )
            } else if (geyser1AlarmLatched && temp1 <= alarm1Temp - alarmHysteresisC) {
                geyser1AlarmLatched = false
                Log.d(TAG, "Geyser 1 temperature alarm re-armed at $temp1 °C")
            }
        }

        if (!alarm2Enabled) {
            geyser2AlarmLatched = false
        } else if (temp2 != null) {
            if (!geyser2AlarmLatched && temp2 >= alarm2Temp) {
                geyser2AlarmLatched = true
                showNotification(
                    "Geyser 2 Temperature",
                    "Geyser 2 has reached ${formatTemp(temp2)} °C (alarm ${formatTemp(alarm2Temp)} °C)"
                )
            } else if (geyser2AlarmLatched && temp2 <= alarm2Temp - alarmHysteresisC) {
                geyser2AlarmLatched = false
                Log.d(TAG, "Geyser 2 temperature alarm re-armed at $temp2 °C")
            }
        }
    }

    private fun formatTemp(value: Float): String {
        return if (value % 1.0f == 0.0f) {
            value.toInt().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", value)
        }
    }

    private fun handleWatchdogMessage(line: String) {
        val p = line.split("|")
        if (p.size < 5) return

        Log.d(TAG, "Watchdog line: $line")

        val type = p[0]
        val source = p[1]

        // Existing WATCHDOG alert format:
        // ALERT|WATCHDOG|device|ip|event|count
        if (source == "WATCHDOG" && p.size >= 6) {
            val device = p[2]
            val ip = p[3]
            val event = p[4]
            val count = p[5]

            val title = when (type.uppercase()) {
                "CRITICAL" -> "Critical Watchdog Alert"
                "MAJOR" -> "Major Watchdog Alert"
                "MINOR" -> "Minor Watchdog Alert"
                "ALERT", "ERROR" -> "Watchdog Alert"
                "OK", "RECOVERY" -> "Watchdog Recovery"
                else -> "Watchdog Notification"
            }
            val body = "$device ($ip) - $event"

            showNotification(title, body)

            val intent = Intent("WATCHDOG_ALERT_EVENT").apply {
                putExtra("line", line)
                putExtra("title", title)
                putExtra("body", body)
                putExtra("device", device)
                putExtra("ip", ip)
                putExtra("event", event)
                putExtra("count", count)
            }
            sendBroadcast(intent)
            return
        }

        // New POWER grid alert format:
        // ALERT|POWER|GRID|OFF|PV=...,GRID=...,BAT=...,LOAD=...
        if (source == "POWER" && p.size >= 5) {
            val category = p[2]   // GRID
            val state = p[3]      // OFF or ON
            val details = p[4]

            val title = when {
                type == "ALERT" && category == "GRID" && state == "OFF" -> "Grid Power Off"
                type == "OK" && category == "GRID" && state == "ON" -> "Grid Power Restored"
                else -> "Power Alert"
            }

            val body = "$category $state - $details"

            showNotification(title, body)

            val intent = Intent("WATCHDOG_ALERT_EVENT").apply {
                putExtra("line", line)
                putExtra("title", title)
                putExtra("body", body)
                putExtra("device", category)
                putExtra("ip", "")
                putExtra("event", state)
                putExtra("count", details)
            }
            sendBroadcast(intent)
            return
        }
    }

    private fun createServiceChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Watchdog Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background watchdog listener"
            }

            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun createAlertChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "Watchdog Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts from ESP32 watchdog"
            }

            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Geyser watchdog")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    private fun showNotification(title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                Log.w(TAG, "Notification permission not granted")
                return
            }
        }

        val builder = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(false)
            .setOngoing(false)

        NotificationManagerCompat.from(this)
            .notify(System.currentTimeMillis().toInt(), builder.build())
    }
}