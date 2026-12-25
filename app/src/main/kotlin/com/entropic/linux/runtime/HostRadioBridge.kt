package com.entropic.linux.runtime

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.provider.Settings
import android.system.Os
import androidx.core.content.ContextCompat
import com.entropic.linux.EntropicContracts
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-Shizuku Android SDK 30-37 Wi-Fi & Bluetooth pass-through bridge.
 * Serves /tmp/entropic/radio.sock for Linux entropic-wifi and entropic-bt CLIs.
 */
class HostRadioBridge(private val context: Context) {

    private val running = AtomicBoolean(false)
    private var bindSocket: LocalSocket? = null
    private var serverSocket: LocalServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var logger: ((String) -> Unit)? = null

    @Volatile private var activeRuntimeDir: File? = null

    val socketFile: File
        get() = File(activeRuntimeDir ?: EntropicContracts.entropicRuntimeDir(context), SOCK_NAME)

    fun start(
        onLog: (String) -> Unit,
        targetRuntimeDir: File = EntropicContracts.entropicRuntimeDir(context)
    ) {
        logger = onLog
        if (running.get()) stop()
        activeRuntimeDir = targetRuntimeDir.apply { mkdirs() }
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread({ acceptLoop() }, "entropic-radio-sock").apply {
            isDaemon = true
            start()
        }
        onLog("[RADIO] Zero-Shizuku Wi-Fi/BT bridge listening on /tmp/entropic/$SOCK_NAME")
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        runCatching { bindSocket?.close() }
        serverSocket = null
        bindSocket = null
        val prev = acceptThread
        acceptThread = null
        prev?.interrupt()
        if (prev != null && prev != Thread.currentThread()) {
            runCatching { prev.join(350L) }
        }
        runCatching { socketFile.delete() }
    }

    private fun acceptLoop() {
        try {
            val sockFile = socketFile
            sockFile.parentFile?.mkdirs()
            sockFile.delete()
            val ls = LocalSocket(LocalSocket.SOCKET_STREAM)
            ls.bind(LocalSocketAddress(sockFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            runCatching { Os.chmod(sockFile.absolutePath, 0x1B6) }
            Os.listen(ls.fileDescriptor, 16)
            bindSocket = ls
            val srv = LocalServerSocket(ls.fileDescriptor)
            serverSocket = srv

            while (running.get()) {
                val client = srv.accept() ?: break
                Thread({ handleClient(client) }, "entropic-radio-req").apply {
                    isDaemon = true
                    start()
                }
            }
        } catch (t: Throwable) {
            if (running.get()) logger?.invoke("[RADIO:WARN] Socket closed: ${t.message}")
        }
    }

    private fun handleClient(client: LocalSocket) {
        try {
            client.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8))
            val line = reader.readLine()?.trim().orEmpty()
            val reply = dispatchCommand(line)
            OutputStreamWriter(client.outputStream, Charsets.UTF_8).use { w ->
                w.write(reply)
                if (!reply.endsWith("\n")) w.write("\n")
                w.flush()
            }
        } catch (t: Throwable) {
            if (running.get()) logger?.invoke("[RADIO:WARN] Client request error: ${t.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun dispatchCommand(raw: String): String {
        val parts = raw.split(Regex("\\s+"), limit = 4)
        val domain = parts.getOrNull(0)?.lowercase().orEmpty()
        val action = parts.getOrNull(1)?.lowercase().orEmpty()
        return when (domain) {
            "wifi" -> when (action) {
                "status", "" -> wifiStatus()
                "scan", "list" -> wifiScan()
                "panel", "switch" -> {
                    proxyOpenSettings("wifi_panel")
                    "Opened Android Wi-Fi connectivity sheet."
                }
                "add" -> {
                    val ssid = parts.getOrNull(2).orEmpty()
                    val pass = parts.getOrNull(3).orEmpty()
                    if (ssid.isBlank()) "Usage: entropic-wifi add <SSID> [PASSWORD]" else addWifiNetwork(ssid, pass)
                }
                else -> "Usage: entropic-wifi [status|scan|panel|add <SSID> <PASS>]"
            }
            "bt" -> when (action) {
                "status", "" -> btStatus()
                "list", "devices" -> btList()
                "panel", "settings", "audio" -> {
                    proxyOpenSettings("bt_settings")
                    "Opened Android Bluetooth settings."
                }
                else -> "Usage: entropic-bt [status|list|panel]"
            }
            else -> "Unknown command. Use entropic-wifi or entropic-bt."
        }
    }

    private fun proxyOpenSettings(actionKind: String, ssid: String = "", pass: String = "") {
        // Proxy through foreground DesktopActivity (:display) to satisfy Android 10-17 BAL restrictions
        if (EntropicContracts.isDisplayProcessRunning(context)) {
            context.sendBroadcast(
                Intent(EntropicContracts.ACTION_OPEN_HOST_SETTINGS)
                    .setPackage(context.packageName)
                    .putExtra(EntropicContracts.EXTRA_HOST_SETTINGS_ACTION, actionKind)
                    .putExtra(EntropicContracts.EXTRA_WIFI_SSID, ssid)
                    .putExtra(EntropicContracts.EXTRA_WIFI_PASS, pass)
            )
            return
        }
        when (actionKind) {
            "wifi_panel" -> openWifiPanel(context)
            "bt_settings" -> openBluetoothSettings(context)
            "wifi_add" -> openWifiAddSheet(context, ssid, pass)
        }
    }

    @SuppressLint("MissingPermission")
    private fun wifiStatus(): String = try {
        buildString {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val nc = if (net != null) cm.getNetworkCapabilities(net) else null
            val lp = if (net != null) cm.getLinkProperties(net) else null
            val enabled = wm?.isWifiEnabled == true
            val onWifi = nc?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            appendLine("Wi-Fi Radio: ${if (enabled) "ON" else "OFF"} | Active Transport: ${if (onWifi) "Wi-Fi" else "Other/Offline"}")
            val info = nc?.transportInfo as? WifiInfo
            if (info != null) {
                appendLine("SSID: ${info.ssid ?: "<hidden>"} | RSSI: ${info.rssi} dBm | Link: ${info.linkSpeed} Mbps")
            }
            val ips = lp?.linkAddresses?.joinToString { it.address.hostAddress.orEmpty() }.orEmpty()
            if (ips.isNotBlank()) appendLine("IPs: $ips")
        }
    } catch (se: SecurityException) {
        "PERMISSION_DENIED: Android blocked Wi-Fi state query (${se.message ?: "missing ACCESS_WIFI_STATE/ACCESS_NETWORK_STATE"}). Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
    }

    @SuppressLint("MissingPermission")
    private fun wifiScan(): String {
        val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLoc) return "PERMISSION_DENIED: Location permission required for Wi-Fi scan. Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return "WifiManager unavailable."
        return try {
            @Suppress("DEPRECATION")
            wm.startScan()
            val results = wm.scanResults.orEmpty()
            if (results.isEmpty()) {
                "No Wi-Fi scan results cached yet (Android may throttle scans or Location services may be OFF; try 'entropic-wifi panel')."
            } else {
                buildString {
                    appendLine("Visible Wi-Fi Networks (${results.size}):")
                    results.sortedByDescending { it.level }.take(20).forEach { r ->
                        @Suppress("DEPRECATION")
                        val ssid = r.SSID.orEmpty().ifBlank { "<hidden>" }
                        appendLine("  $ssid | ${r.level} dBm | ${r.frequency} MHz | ${r.capabilities}")
                    }
                }
            }
        } catch (se: SecurityException) {
            "PERMISSION_DENIED: Android blocked Wi-Fi scan (${se.message ?: "ACCESS_FINE_LOCATION/NEARBY_WIFI_DEVICES revoked"}). Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        } catch (t: Throwable) {
            "Wi-Fi scan error: ${t.message}"
        }
    }

    private fun addWifiNetwork(ssid: String, pass: String): String {
        return runCatching {
            proxyOpenSettings("wifi_add", ssid, pass)
            "Opened Android confirmation sheet to save & join '$ssid'."
        }.getOrElse { "Could not open Wi-Fi add sheet: ${it.message}" }
    }

    @SuppressLint("MissingPermission")
    private fun btStatus(): String {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter ?: return "Bluetooth hardware unavailable."
        val canConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!canConnect) return "PERMISSION_DENIED: BLUETOOTH_CONNECT permission not granted. Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        return try {
            val enabled = adapter.isEnabled
            val count = adapter.bondedDevices?.size ?: 0
            "Bluetooth Radio: ${if (enabled) "ON" else "OFF"} | Paired Devices: $count (run 'entropic-bt list' or 'entropic-bt panel')"
        } catch (se: SecurityException) {
            "PERMISSION_DENIED: Android blocked Bluetooth status query (${se.message ?: "BLUETOOTH_CONNECT revoked"}). Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        } catch (t: Throwable) {
            "Bluetooth status error: ${t.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun btList(): String {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter ?: return "Bluetooth hardware unavailable."
        val canConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!canConnect) return "PERMISSION_DENIED: BLUETOOTH_CONNECT permission not granted. Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        return try {
            val devices = adapter.bondedDevices.orEmpty()
            if (devices.isEmpty()) {
                "No paired Bluetooth devices. Run 'entropic-bt panel' to pair."
            } else {
                buildString {
                    appendLine("Paired Bluetooth Devices (${devices.size}):")
                    devices.forEach { dev ->
                        appendLine("  ${dev.name ?: "Unnamed"} [${dev.address}]")
                    }
                }
            }
        } catch (se: SecurityException) {
            "PERMISSION_DENIED: Android blocked Bluetooth device list (${se.message ?: "BLUETOOTH_CONNECT revoked"}). Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        } catch (t: Throwable) {
            "Bluetooth list error: ${t.message}"
        }
    }

    companion object {
        const val SOCK_NAME = "radio.sock"

        fun openWifiPanel(context: Context) {
            val intent = Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }.onFailure {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }

        fun openWifiAddSheet(context: Context, ssid: String, pass: String) {
            if (ssid.isBlank()) return
            val builder = WifiNetworkSuggestion.Builder().setSsid(ssid)
            if (pass.isNotBlank()) builder.setWpa2Passphrase(pass)
            val list = arrayListOf(builder.build())
            val intent = Intent(Settings.ACTION_WIFI_ADD_NETWORKS).apply {
                putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, list)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }

        fun openBluetoothSettings(context: Context) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
