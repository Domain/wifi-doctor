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
    val channel: Int,
    /** 频宽（MHz）：20/40/80/160/320；系统不支持或未知时为 0 */
    val widthMhz: Int = 0,
    /** 频段中心频率（ScanResult.centerFreq0），未知时为 0 */
    val centerFreq: Int = 0,
    /** Wi-Fi 标准（Wi-Fi 4/5/6/7），系统不支持时为空 */
    val standard: String = "",
    /** 能力描述（含加密方式），用于识别开放/WEP/TKIP 等弱加密 */
    val capabilities: String = ""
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
    val ipv6: List<String> = emptyList(),
    /** IPv6 默认网关（如 fe80::...），没有为空 */
    val ipv6Gateway: String = "",
    /** 当前网络设置的 HTTP 代理（host:port），没有为空 */
    val httpProxy: String = "",
    /** 当前活动网络是否是 VPN */
    val vpn: Boolean = false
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

    private fun standardName(value: Int): String = when (value) {
        ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4"
        ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5"
        ScanResult.WIFI_STANDARD_11AX -> "Wi-Fi 6"
        ScanResult.WIFI_STANDARD_11BE -> "Wi-Fi 7"
        ScanResult.WIFI_STANDARD_LEGACY -> "旧版 Wi-Fi"
        else -> ""
    }

    private fun standardName(info: WifiInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        return try {
            standardName(info.wifiStandard)
        } catch (_: Exception) {
            ""
        }
    }

    /** ScanResult.channelWidth 的整数枚举转成 MHz（API 30+；不直接引用高版本常量，避免旧系统崩溃） */
    private fun widthMhzOf(value: Int): Int = when (value) {
        0 -> 20
        1 -> 40
        2 -> 80
        3 -> 160
        4 -> 160 // 80+80
        5 -> 320
        else -> 0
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
        // 正常情况下用系统默认网络；IPv4 没拿到时系统可能暂时不算它“可用”，
        // 这里兜底在当前所有网络里找一个 Wi-Fi，确保仍能读到 IPv6 等地址信息。
        val network = cm.activeNetwork
            ?: cm.allNetworks.firstOrNull { n ->
                try {
                    cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                } catch (_: Exception) {
                    false
                }
            }
            ?: return null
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
        val ipv6Gw = lp.routes
            .firstOrNull { it.isDefaultRoute && it.gateway is Inet6Address }
            ?.gateway?.hostAddress?.substringBefore('%') ?: ""
        val proxy = try {
            lp.httpProxy?.let { if (!it.host.isNullOrEmpty()) "${it.host}:${it.port}" else "" } ?: ""
        } catch (_: Exception) {
            ""
        }
        val vpn = try {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        } catch (_: Exception) {
            false
        }

        return NetConfig(
            ip = ipv4?.hostAddress ?: "",
            prefixLength = link?.prefixLength ?: 0,
            gateway = gw,
            dns = dns,
            mtu = lp.mtu,
            validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            ipv6 = ipv6,
            ipv6Gateway = ipv6Gw,
            httpProxy = proxy,
            vpn = vpn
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
            val width: Int
            val center: Int
            val std: String
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                width = try { widthMhzOf(it.channelWidth) } catch (_: Exception) { 0 }
                center = try { it.centerFreq0 } catch (_: Exception) { 0 }
                std = try { standardName(it.wifiStandard) } catch (_: Exception) { "" }
            } else {
                width = 0
                center = 0
                std = ""
            }
            ApInfo(
                ssid = it.SSID ?: "",
                bssid = it.BSSID ?: "",
                rssi = it.level,
                frequency = it.frequency,
                band = bandOf(it.frequency),
                channel = channelOf(it.frequency),
                widthMhz = width,
                centerFreq = center,
                standard = std,
                capabilities = it.capabilities ?: ""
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
