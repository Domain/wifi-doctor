package com.wifidoctor.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/** 一次 ping 测试的统计结果 */
data class PingStats(
    val host: String,
    val sent: Int,
    val received: Int,
    val lossPct: Int,
    val minMs: Double,
    val avgMs: Double,
    val maxMs: Double,
    val jitterMs: Double
) {
    val reachable: Boolean get() = received > 0
}

data class DnsResult(
    val domain: String,
    val ok: Boolean,
    val ms: Long,
    val addresses: List<String>
)

data class DnsTest(val results: List<DnsResult>) {
    val total: Int get() = results.size
    val failed: Int get() = results.count { !it.ok }
    val worstMs: Long get() = results.filter { it.ok }.maxOfOrNull { it.ms } ?: 0L
}

/** 一次 TCP 连接尝试的结果 */
data class TcpResult(
    val label: String,
    val host: String,
    val ip: String,
    val port: Int,
    val ok: Boolean,
    val ms: Long,
    val error: String = ""
)

/** 「网页连接」对照探测：IPv4 TCP 多次尝试 + 网关 TCP + IPv6 TCP + IPv4 UDP DNS */
data class TcpCheck(
    val ipv4: List<TcpResult>,
    val ipv6: TcpResult? = null,
    val udpDnsOk: Boolean? = null,
    val gatewayOk: Boolean? = null,
    val gatewayMs: Long = 0
) {
    val ipv4Total: Int get() = ipv4.size
    val ipv4Ok: Int get() = ipv4.count { it.ok }
    val ipv4Fail: Int get() = ipv4Total - ipv4Ok
}

/**
 * 分层探测：手机 → 路由器（网关）、路由器 → 外网、DNS 解析、路由层级、周边 Wi-Fi。
 */
object NetProbe {

    private val pingBinary: String by lazy {
        if (File("/system/bin/ping").exists()) "/system/bin/ping" else "ping"
    }

    private fun runCommand(cmd: List<String>, timeoutSec: Long): String {
        try {
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    process.inputStream.bufferedReader().forEachLine { sb.appendLine(it) }
                } catch (_: Exception) {
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            reader.join(800)
            return sb.toString()
        } catch (e: Exception) {
            return ""
        }
    }

    fun isPrivateIp(ip: String): Boolean {
        val p = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (p.size != 4) return false
        val a = p[0]
        val b = p[1]
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    /** 连续 ping，返回丢包、延迟和抖动统计 */
    fun ping(host: String, count: Int, intervalSec: Double = 0.5): PingStats? {
        if (host.isBlank() || count <= 0) return null
        val withInterval = runCommand(
            listOf(pingBinary, "-c", count.toString(), "-i", intervalSec.toString(), "-W", "1", host),
            count + 15L
        )
        parsePingOutput(host, withInterval)?.let { return it }
        // 部分机型不支持 -i，退回默认间隔
        val fallback = runCommand(listOf(pingBinary, "-c", count.toString(), "-W", "1", host), count * 2L + 15L)
        return parsePingOutput(host, fallback)
    }

    /** 单次 ping，供连续监测每轮调用 */
    fun pingOnce(host: String): PingStats? {
        if (host.isBlank()) return null
        val out = runCommand(listOf(pingBinary, "-c", "1", "-W", "1", host), 6)
        return parsePingOutput(host, out)
    }

    fun parsePingOutput(host: String, out: String): PingStats? {
        if (out.isBlank()) return null
        val samples = Regex("""time[=<]\s*([\d.]+)\s*ms""")
            .findAll(out)
            .mapNotNull { it.groupValues[1].toDoubleOrNull() }
            .toList()
        val summary = Regex(
            """(\d+)\s+(?:packets\s+)?transmitted,\s*(\d+)\s+(?:packets\s+)?received""",
            RegexOption.IGNORE_CASE
        ).find(out)
        if (samples.isEmpty() && summary == null) return null

        val sent = summary?.groupValues?.get(1)?.toIntOrNull() ?: samples.size
        val received = summary?.groupValues?.get(2)?.toIntOrNull() ?: samples.size
        if (sent <= 0) return null

        val lossFromTag = Regex("""([\d.]+)%\s*packet\s*loss""", RegexOption.IGNORE_CASE)
            .find(out)?.groupValues?.get(1)?.toDoubleOrNull()
        val loss = lossFromTag?.roundToInt() ?: ((sent - received) * 100.0 / sent).roundToInt()

        val rtt = Regex("""(?:rtt|round-trip)[^=]*=\s*([\d.]+)/([\d.]+)/([\d.]+)/([\d.]+)""").find(out)
        var min = 0.0
        var avg = 0.0
        var max = 0.0
        var jitter = 0.0
        if (rtt != null) {
            min = rtt.groupValues[1].toDoubleOrNull() ?: 0.0
            avg = rtt.groupValues[2].toDoubleOrNull() ?: 0.0
            max = rtt.groupValues[3].toDoubleOrNull() ?: 0.0
            jitter = rtt.groupValues[4].toDoubleOrNull() ?: 0.0
        } else if (samples.isNotEmpty()) {
            min = samples.min()
            max = samples.max()
            avg = samples.average()
            jitter = if (samples.size > 1) samples.zipWithNext { a, b -> abs(b - a) }.average() else 0.0
        }

        return PingStats(
            host = host,
            sent = sent,
            received = received,
            lossPct = loss.coerceIn(0, 100),
            minMs = round1(min),
            avgMs = round1(avg),
            maxMs = round1(max),
            jitterMs = round1(jitter)
        )
    }

    /** 解析常用域名，测成功率和耗时 */
    fun dnsTest(domains: List<String>): DnsTest {
        val executor = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        val results = domains.map { domain ->
            val t0 = System.nanoTime()
            var ok = false
            var addrs: List<String> = emptyList()
            try {
                val future = executor.submit(Callable {
                    InetAddress.getAllByName(domain).mapNotNull { it.hostAddress }
                })
                val list = future.get(2500, TimeUnit.MILLISECONDS)
                ok = list.isNotEmpty()
                addrs = list
            } catch (_: Exception) {
                ok = false
            }
            val ms = (System.nanoTime() - t0) / 1_000_000
            DnsResult(domain, ok, ms, addrs)
        }
        executor.shutdownNow()
        return DnsTest(results)
    }

    /**
     * DNS 劫持 / 异常检测：解析一个必定不存在的随机域名（.invalid 保留域名）。
     * 正常 DNS 应返回 NXDOMAIN（抛 UnknownHostException）；如果反而返回了 IP，说明 DNS 被劫持/重定向。
     */
    fun dnsHijackCheck(): Boolean {
        val host = "wd-check-${System.currentTimeMillis().toString(36)}.invalid"
        return try {
            InetAddress.getAllByName(host).isNotEmpty()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 用 TTL=2 的 ping 探测第二跳路由：如果返回一个私网地址且不是当前网关，
     * 说明数据先到主路由、又经过光猫，即光猫和主路由都在做路由（双 NAT）。
     * 返回 null 表示无法判断（设备不支持 -t 等）。
     */
    fun secondHop(publicIp: String, gateway: String): String? {
        val out = runCommand(listOf(pingBinary, "-c", "1", "-t", "2", "-W", "1", publicIp), 8)
        if (out.isBlank()) return null
        val m = Regex("""[Ff]rom\s+([\d.]+)""").find(out) ?: return null
        val ip = m.groupValues[1]
        if (ip == gateway) return null
        return ip
    }

    // ---------- 网页连接对照探测（IPv4 TCP / IPv6 TCP / UDP DNS） ----------

    private data class TcpTarget(val label: String, val host: String, val port: Int)

    private val V4_TARGETS = listOf(
        TcpTarget("阿里DNS", "223.5.5.5", 443),
        TcpTarget("腾讯", "www.qq.com", 443),
        TcpTarget("WorkBuddy", "www.workbuddy.cn", 443)
    )

    private fun isIpv4Literal(host: String): Boolean =
        Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(host)

    private fun resolveFor(host: String, family: Int): InetAddress? {
        return try {
            if (family == 4 && isIpv4Literal(host)) return InetAddress.getByName(host)
            val all = InetAddress.getAllByName(host)
            if (family == 6) all.firstOrNull { it is Inet6Address }
            else all.firstOrNull { it is Inet4Address }
        } catch (e: Exception) {
            null
        }
    }

    /** 单次 TCP 连接测试（指定 IPv4 或 IPv6），返回是否连通与耗时 */
    fun connectTcp(label: String, host: String, port: Int, family: Int, timeoutMs: Int): TcpResult {
        val t0 = System.nanoTime()
        fun elapsed(): Long = (System.nanoTime() - t0) / 1_000_000
        val addr = resolveFor(host, family)
            ?: return TcpResult(
                label, host, "", port, false, elapsed(),
                if (family == 6) "无 IPv6 地址" else "解析失败"
            )
        var sock: Socket? = null
        return try {
            sock = Socket()
            sock.connect(InetSocketAddress(addr, port), timeoutMs)
            TcpResult(label, host, addr.hostAddress ?: "", port, true, elapsed())
        } catch (e: SocketTimeoutException) {
            TcpResult(label, host, addr.hostAddress ?: "", port, false, elapsed(), "超时")
        } catch (e: Exception) {
            TcpResult(label, host, addr.hostAddress ?: "", port, false, elapsed(), e.javaClass.simpleName)
        } finally {
            try { sock?.close() } catch (_: Exception) {
            }
        }
    }

    /** 连续监测用：对固定 IPv4 目标做一次 TCP 连接（1.5 秒超时） */
    fun tcpOnce(host: String, port: Int, timeoutMs: Int = 1500): TcpResult =
        connectTcp("外网", host, port, 4, timeoutMs)

    /** 直接向 223.5.5.5 发一个 UDP DNS 查询，验证 IPv4 UDP 通路 */
    fun udpDns(server: String = "223.5.5.5", timeoutMs: Int = 2000): Boolean {
        var socket: DatagramSocket? = null
        return try {
            val bos = ByteArrayOutputStream()
            // DNS 头：ID=0x1234，标准查询，RD=1，1 个问题
            bos.write(0x12); bos.write(0x34); bos.write(0x01); bos.write(0x00)
            bos.write(0x00); bos.write(0x01); bos.write(0x00); bos.write(0x00)
            bos.write(0x00); bos.write(0x00); bos.write(0x00); bos.write(0x00)
            for (part in "www.baidu.com".split(".")) {
                bos.write(part.length)
                bos.write(part.toByteArray(Charsets.US_ASCII))
            }
            bos.write(0x00); bos.write(0x00); bos.write(0x01); bos.write(0x00); bos.write(0x01)
            val data = bos.toByteArray()

            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            val addr = InetAddress.getByName(server)
            socket.send(DatagramPacket(data, data.size, addr, 53))
            val buf = ByteArray(512)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            resp.length >= 12 && buf[0] == 0x12.toByte() && buf[1] == 0x34.toByte()
        } catch (e: Exception) {
            false
        } finally {
            try { socket?.close() } catch (_: Exception) {
            }
        }
    }

    /**
     * 网页连接对照探测：2 轮并发访问 3 个外网 IPv4 443 目标，
     * 同时测网关 TCP 80、IPv6 TCP 443（若手机有 IPv6 地址）和 IPv4 UDP DNS。
     * 正常约 1 秒完成；全部失败时约 5～6 秒。
     */
    fun tcpCheck(gateway: String?, hasIpv6: Boolean): TcpCheck {
        val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }
        fun <T> await(f: Future<T>?): T? = try {
            f?.get(4500, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            null
        }
        try {
            val gwF = if (!gateway.isNullOrEmpty()) {
                pool.submit(Callable { connectTcp("网关", gateway, 80, 4, 2000) })
            } else null
            val v6F = if (hasIpv6) {
                pool.submit(Callable { connectTcp("腾讯IPv6", "www.qq.com", 443, 6, 2500) })
            } else null
            val udpF = pool.submit(Callable { udpDns("223.5.5.5", 2000) })

            val round1 = V4_TARGETS.map { t ->
                pool.submit(Callable { connectTcp(t.label, t.host, t.port, 4, 2500) })
            }
            val res1 = round1.mapNotNull { await(it) }
            Thread.sleep(350)
            val round2 = V4_TARGETS.map { t ->
                pool.submit(Callable { connectTcp(t.label, t.host, t.port, 4, 2500) })
            }
            val res2 = round2.mapNotNull { await(it) }

            val gw = await(gwF)
            val v6 = await(v6F)
            val udp = await(udpF)
            return TcpCheck(
                ipv4 = res1 + res2,
                ipv6 = v6,
                udpDnsOk = udp,
                gatewayOk = gw?.ok,
                gatewayMs = gw?.ms ?: 0
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private fun round1(v: Double): Double = (v * 10).roundToInt() / 10.0
}
