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
        /* R9-15: LocalServerSocket(fd) adopts the SAME descriptor bindSocket wraps —
         * closing both was a double close of one fd, and a concurrent fd allocation
         * (accept thread, another bridge's wake pipe) could be handed the just-freed
         * number and closed behind its back. One owner closes; the alias is just nulled. */
        runCatching { serverSocket?.close() }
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
                "panel", "switch" -> if (proxyOpenSettings("wifi_panel")) {
                    "Opened Android Wi-Fi connectivity sheet."
                } else {
                    "Cannot open the Wi-Fi sheet from background — open the Entropic desktop first (Android background-activity restriction)."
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
                "panel", "settings", "audio" -> if (proxyOpenSettings("bt_settings")) {
                    "Opened Android Bluetooth settings."
                } else {
                    "Cannot open Bluetooth settings from background — open the Entropic desktop first (Android background-activity restriction)."
                }
                else -> "Usage: entropic-bt [status|list|panel]"
            }
            else -> "Unknown command. Use entropic-wifi or entropic-bt."
        }
    }

    private fun proxyOpenSettings(actionKind: String, ssid: String = "", pass: String = ""): Boolean {
        // Proxy through foreground DesktopActivity (:display) to satisfy Android 10-17 BAL restrictions.
        // A direct startActivity from the :session service is a background-activity launch that
        // Android 10+ silently blocks — report that honestly instead of pretending a sheet appeared.
        if (EntropicContracts.isDisplayProcessRunning(context)) {
            context.sendBroadcast(
                Intent(EntropicContracts.ACTION_OPEN_HOST_SETTINGS)
                    .setPackage(context.packageName)
                    .putExtra(EntropicContracts.EXTRA_HOST_SETTINGS_ACTION, actionKind)
                    .putExtra(EntropicContracts.EXTRA_WIFI_SSID, ssid)
                    .putExtra(EntropicContracts.EXTRA_WIFI_PASS, pass)
            )
            return true
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun wifiStatus(): String = buildString {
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
            // WifiInfo's SSID/RSSI/linkSpeed getters throw SecurityException when location
            // permission is revoked — reply with an honest status line instead of letting
            // the exception close the radio connection (R6 minor).
            appendLine(
                runCatching { "SSID: ${info.ssid ?: "<hidden>"} | RSSI: ${info.rssi} dBm | Link: ${info.linkSpeed} Mbps" }
                    .getOrElse { "SSID/RSSI unavailable (location permission revoked)" }
            )
        }
        val ips = lp?.linkAddresses?.joinToString { it.address.hostAddress.orEmpty() }.orEmpty()
        if (ips.isNotBlank()) appendLine("IPs: $ips")
    }

    @SuppressLint("MissingPermission")
    private fun wifiScan(): String {
        val hasLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLoc) return "Location permission required for Wi-Fi scan. Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return "WifiManager unavailable."
        @Suppress("DEPRECATION")
        runCatching { wm.startScan() }
        val results = runCatching { wm.scanResults }.getOrDefault(emptyList())
        if (results.isEmpty()) return "No Wi-Fi scan results cached yet (try entropic-wifi panel)."
        return buildString {
            appendLine("Visible Wi-Fi Networks (${results.size}):")
            results.sortedByDescending { it.level }.take(20).forEach { r ->
                @Suppress("DEPRECATION")
                val ssid = r.SSID.orEmpty().ifBlank { "<hidden>" }
                appendLine("  $ssid | ${r.level} dBm | ${r.frequency} MHz | ${r.capabilities}")
            }
        }
    }

    private fun addWifiNetwork(ssid: String, pass: String): String {
        return runCatching {
            if (proxyOpenSettings("wifi_add", ssid, pass)) {
                "Opened Android confirmation sheet to save & join '$ssid'."
            } else {
                "Could not open the Wi-Fi add sheet: open the Entropic desktop first (Android blocks background activity launches)."
            }
        }.getOrElse { "Could not open Wi-Fi add sheet: ${it.message}" }
    }

    @SuppressLint("MissingPermission")
    private fun btStatus(): String {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter ?: return "Bluetooth hardware unavailable."
        val canConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!canConnect) return "Bluetooth permission not granted. Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        val enabled = runCatching { adapter.isEnabled }.getOrDefault(false)
        val count = runCatching { adapter.bondedDevices?.size ?: 0 }.getOrDefault(0)
        return "Bluetooth Radio: ${if (enabled) "ON" else "OFF"} | Paired Devices: $count (run 'entropic-bt list' or 'entropic-bt panel')"
    }

    @SuppressLint("MissingPermission")
    private fun btList(): String {
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter ?: return "Bluetooth hardware unavailable."
        val canConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!canConnect) return "Bluetooth permission not granted. Open EntropicLinux Settings -> Grant Cam/Wi-Fi/BT."
        val devices = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        if (devices.isEmpty()) return "No paired Bluetooth devices. Run 'entropic-bt panel' to pair."
        return buildString {
            appendLine("Paired Bluetooth Devices (${devices.size}):")
            devices.forEach { dev ->
                appendLine("  ${dev.name ?: "Unnamed"} [${dev.address}]")
            }
        }
    }

    companion object {
        const val SOCK_NAME = "radio.sock"

        /**
         * R8-3: the guest "open this app in Android" request (android-open.req, written by
         * entropic-x11-shell.c / entropic-wl-presentd.c) must be executed by the FOREGROUND
         * :display process — a bare startActivity from the background :session service is a
         * background-activity launch that Android 10+ silently drops. Same proxy contract as
         * proxyOpenSettings above, for arbitrary package launches; the DesktopActivity
         * receiver performs the actual launch under its "open_app" action kind.
         */
        fun proxyOpenAndroidApp(context: Context, targetPackage: String): Boolean {
            if (targetPackage.isBlank()) return false
            if (EntropicContracts.isDisplayProcessRunning(context)) {
                context.sendBroadcast(
                    Intent(EntropicContracts.ACTION_OPEN_HOST_SETTINGS)
                        .setPackage(context.packageName)
                        .putExtra(EntropicContracts.EXTRA_HOST_SETTINGS_ACTION, "open_app")
                        .putExtra(EntropicContracts.EXTRA_HOST_OPEN_PACKAGE, targetPackage)
                )
                return true
            }
            return false
        }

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
