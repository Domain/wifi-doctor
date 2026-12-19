package com.wifidoctor.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address
import java.net.Inet6Address

/** 一次扫描到的 AP 信息 */
data class ApInfo(
    val ssid: String,
    val bssid: String,
    val rssi: Int,
    val frequency: Int,
    val band: String,
    val channel: Int
)

/** 手机当前连接状态 */
data class ConnInfo(
    val ssid: String,
    val bssid: String,
    val rssi: Int,
    val frequency: Int,
    val band: String,
    val channel: Int,
    val linkSpeed: Int,
    /** Wi-Fi 标准（如 Wi-Fi 6 / Wi-Fi 7），系统不支持时为空 */
    val standard: String = ""
)

/** 当前网络的地址配置 */
data class NetConfig(
    val ip: String,
    val prefixLength: Int,
    val gateway: String,
    val dns: List<String>,
    val mtu: Int,
    val validated: Boolean,
    val ipv6: List<String> = emptyList()
)

object WifiProbe {

    fun bandOf(freq: Int): String = when {
        freq in 2400..2499 -> "2.4G"
        freq in 4900..5895 -> "5G"
        freq >= 5900 -> "6G"
        else -> "?"
    }

    fun channelOf(freq: Int): Int = when {
        freq == 2484 -> 14
        freq in 2412..2472 -> (freq - 2407) / 5
        freq in 5000..5895 -> (freq - 5000) / 5
        freq in 5950..7125 -> (freq - 5950) / 5
        else -> 0
    }

    fun signalLabel(rssi: Int): String = when {
        rssi >= -55 -> "极好"
        rssi >= -67 -> "良好"
        rssi >= -75 -> "一般"
        else -> "弱"
    }

    private fun manager(context: Context): WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private fun standardName(info: WifiInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        return try {
            when (info.wifiStandard) {
                ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4"
                ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5"
                ScanResult.WIFI_STANDARD_11AX -> "Wi-Fi 6"
                ScanResult.WIFI_STANDARD_11BE -> "Wi-Fi 7"
                ScanResult.WIFI_STANDARD_LEGACY -> "旧版 Wi-Fi"
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    @SuppressLint("MissingPermission")
    fun current(context: Context): ConnInfo? {
        val info = try {
            manager(context)?.connectionInfo
        } catch (e: Exception) {
            null
        } ?: return null

        val bssid = try { info.bssid } catch (e: Exception) { null }
        if (bssid.isNullOrEmpty() || bssid == "00:00:00:00:00:00") return null

        val freq = try { info.frequency } catch (e: Exception) { 0 }
        val ssid = try { info.ssid?.trim('"') ?: "" } catch (e: Exception) { "" }
        val linkSpeed = try { info.linkSpeed } catch (e: Exception) { 0 }
        val standard = standardName(info)

        return ConnInfo(
            ssid = ssid,
            bssid = bssid,
            rssi = info.rssi,
            frequency = freq,
            band = bandOf(freq),
            channel = channelOf(freq),
            linkSpeed = linkSpeed,
            standard = standard
        )
    }

    @SuppressLint("MissingPermission")
    fun netConfig(context: Context): NetConfig? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val network = cm.activeNetwork ?: return null
        val lp = cm.getLinkProperties(network) ?: return null
        val caps = cm.getNetworkCapabilities(network)

        val link = lp.linkAddresses.firstOrNull { it.address is Inet4Address }
        val ipv4 = link?.address as? Inet4Address
        val gw = lp.routes
            .firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress ?: ""
        val dns = lp.dnsServers.mapNotNull { it.hostAddress }.filter { it.isNotEmpty() }
        // 只保留全局 IPv6 地址（排除链路本地/回环），用来判断手机是否具备 IPv6 上网条件
        val ipv6 = lp.linkAddresses.mapNotNull { it.address }
            .filterIsInstance<Inet6Address>()
            .filter { !it.isLinkLocalAddress && !it.isLoopbackAddress && !it.isAnyLocalAddress }
            .mapNotNull { it.hostAddress }

        return NetConfig(
            ip = ipv4?.hostAddress ?: "",
            prefixLength = link?.prefixLength ?: 0,
            gateway = gw,
            dns = dns,
            mtu = lp.mtu,
            validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            ipv6 = ipv6
        )
    }

    @SuppressLint("MissingPermission")
    fun scan(context: Context): List<ApInfo> {
        val results = try {
            manager(context)?.scanResults
        } catch (e: SecurityException) {
            emptyList()
        } catch (e: Exception) {
            emptyList()
        } ?: return emptyList()

        return results.map {
            ApInfo(
                ssid = it.SSID ?: "",
                bssid = it.BSSID ?: "",
                rssi = it.level,
                frequency = it.frequency,
                band = bandOf(it.frequency),
                channel = channelOf(it.frequency)
            )
        }.sortedByDescending { it.rssi }
    }

    @SuppressLint("MissingPermission")
    fun requestScan(context: Context) {
        try {
            manager(context)?.startScan()
        } catch (e: Exception) {
            // 系统会对扫描做节流，失败可以忽略
        }
    }
}
