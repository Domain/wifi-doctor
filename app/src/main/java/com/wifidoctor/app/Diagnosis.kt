package com.wifidoctor.app

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 网络质量诊断引擎：
 * 输入一次分层探测的结果（无线、地址、网关 ping、外网 ping、DNS、周边 AP、路由层级），
 * 输出「有没有问题 + 按什么顺序解决」。
 */
object Diagnosis {

    const val PUBLIC_IP = "223.5.5.5"

    enum class Level { GOOD, WARN, BAD }

    data class Finding(val level: Level, val title: String, val detail: String)

    data class Action(val title: String, val where: String, val how: String, val why: String)

    /** 分层体检结果：手机↔路由 / 路由↔外网 / 网页连接 / 域名解析 */
    data class LayerCheck(
        val name: String,
        val status: Level,
        val known: Boolean,
        val note: String
    )

    /** 连续监测抓到的断流事件 */
    data class OutageEvent(
        val at: String,
        val durationSec: Int,
        val gatewayDown: Boolean,
        val internetDown: Boolean,
        val tcpDown: Boolean = false
    )

    /** 连续监测中发现的 mesh 节点切换（BSSID 变化） */
    data class RoamEvent(
        val at: String,
        val from: String,
        val to: String
    )

    data class MonitorSummary(
        val totalRounds: Int,
        val durationSec: Int,
        val gatewayFailPct: Int,
        val internetFailPct: Int,
        val events: List<OutageEvent>,
        val tcpFailPct: Int = 0,
        /** 监测期间手机在 mesh 节点之间切换的记录 */
        val roams: List<RoamEvent> = emptyList()
    )

    data class Snapshot(
        val timeLabel: String,
        val conn: ConnInfo?,
        val net: NetConfig?,
        val gatewayPing: PingStats?,
        val internetPing: PingStats?,
        val dns: DnsTest?,
        val aps: List<ApInfo>,
        val secondHop: String?,
        val monitor: MonitorSummary? = null,
        val tcp: TcpCheck? = null,
        /** 当前连接的接入点在 MeshStore 里的名字（为空表示还没标记） */
        val nodeName: String = "",
        /** DNS 劫持检测：不存在的随机域名是否被解析出了地址 */
        val dnsHijack: Boolean = false
    )

    class Report {
        var level: Level = Level.GOOD
        var headline: String = ""
        val findings = ArrayList<Finding>()
        val actions = ArrayList<Action>()
        val extraActions = ArrayList<Action>()
        var text: String = ""
        /** 一句话体检结论：哪一层异常、其余是否正常 */
        var summary: String = ""
        /** 诊断时间，形如 2026-12-16 01:58:07 */
        var timeLabel: String = ""
        /** 四层体检结果 */
        val layers = ArrayList<LayerCheck>()
        /** 连续监测摘要（仅连续监测时非空） */
        var monitor: MonitorSummary? = null
        /** 信道环境分析（当前信道的干扰源、干扰评分与推荐信道） */
        var env: ChannelAdvisor.BandPlan? = null
    }

    private fun fmt(ms: Double): String =
        if (ms >= 100) ms.roundToInt().toString() else String.format(Locale.US, "%.1f", ms)

    fun analyze(s: Snapshot): Report {
        val r = Report()
        r.timeLabel = s.timeLabel
        r.monitor = s.monitor
        val conn = s.conn

        if (conn == null) {
            r.level = Level.BAD
            r.headline = "没有检测到已连接的 Wi-Fi"
            r.findings.add(
                Finding(
                    Level.BAD, "未连接 Wi-Fi",
                    "手机现在没有连在 Wi-Fi 上（或者连在移动数据上）。请先连上家里的 2.4G 或 5G Wi-Fi，再点「开始诊断」。"
                )
            )
            r.actions.add(
                Action(
                    "连接家里的 Wi-Fi 后重新诊断", "手机 WLAN 设置",
                    "选择一个家里的 Wi-Fi 并连接，然后回到本 App 点「开始诊断」。",
                    "诊断是基于当前连接的 Wi-Fi 进行分层探测的。"
                )
            )
            computeLayers(s, r)
            r.text = buildText(r, s)
            return r
        }

        val net = s.net
        val gw = s.gatewayPing
        val inet = s.internetPing
        val dns = s.dns
        val rssi = conn.rssi
        val is24 = conn.band == "2.4G"
        val is5g = conn.band == "5G"
        val weakCut = if (is5g) -72 else -70
        val goodCut = if (is5g) -65 else -60
        val mon = s.monitor
        val monEvents = mon?.events ?: emptyList()
        val roams = mon?.roams ?: emptyList()
        val gatewayOutage = monEvents.any { it.gatewayDown }

        // 周边同频 / 重叠信道统计：2.4G 的 40MHz 频宽会占用 1–5 共 5 个信道，邻居在相邻信道也会互相干扰
        // 自家网络（同一台路由器的其它 SSID、同 SSID 的 mesh 节点及其它 SSID）共用自家射频，不算周边干扰
        val ownBssids = ChannelAdvisor.ownBssids(conn, s.aps)
        val bandAps = if (conn.channel > 0) {
            s.aps.filter {
                it.band == conn.band && it.rssi >= -78 &&
                    !ChannelAdvisor.isOwnAp(it, conn, ownBssids)
            }
        } else emptyList()
        val sameChannelAps = if (conn.channel > 0) bandAps.filter { it.channel == conn.channel } else emptyList()
        val overlap24Aps = if (is24 && conn.channel > 0) {
            bandAps.filter { abs(it.channel - conn.channel) in 1..4 }
        } else emptyList()
        // 2.4G 开了 40MHz（协商 ≥200Mbps）本身就是固定判据：占住 1–5 共 5 个信道，哪怕扫不到邻居也抗干扰差
        val wide24 = is24 && conn.linkSpeed >= 200
        val congested2g = is24 && conn.channel > 0 &&
            (wide24 || sameChannelAps.size >= 3 || (sameChannelAps.isNotEmpty() && sameChannelAps.size + overlap24Aps.size >= 4))
        // 同一位置能扫到的 5G 信号（用来判断「切 5G」是否可行）
        val nearby5g = if (is24) {
            s.aps.filter { it.band == "5G" && it.rssi >= -78 && it.ssid.isNotBlank() }
                .sortedByDescending { it.rssi }
        } else emptyList()
        val gwSlow = gw != null && (gw.avgMs > 25.0 || gw.jitterMs > 20.0)
        val gwProblem = gw != null && (gw.lossPct >= 5 || gwSlow)
        val needSwitch5g = is24 && (gwProblem || gatewayOutage || congested2g)
        // 信道环境：当前信道有哪些干扰源、重叠多少、推荐信道
        val env = ChannelAdvisor.analyze(conn, s.aps)
        r.env = env
        val dnsHijacked = s.dnsHijack
        // 漫游粘滞：同一位置扫到同一网络（同 SSID）的另一个节点明显更强，但手机还连着当前节点
        val meshPeer = env?.meshPeers?.firstOrNull()
        val stickyNode = meshPeer != null && meshPeer.rssi - conn.rssi >= 12

        // ---------- 1. 地址 / DHCP ----------
        val ipv4Missing = net != null && (net.ip.isEmpty() || net.ip.startsWith("169.254."))
        val ipv6Only = ipv4Missing && net?.ipv6?.isNotEmpty() == true
        val dhcpBroken = net == null || ipv4Missing || net.gateway.isEmpty()
        if (ipv6Only) {
            val v6List = net?.ipv6 ?: emptyList()
            val v6Gw = net?.ipv6Gateway?.takeIf { it.isNotEmpty() }
            r.findings.add(
                Finding(
                    Level.BAD, "只有 IPv6、没拿到 IPv4 地址（DHCPv4 未完成）",
                    "手机连上了 Wi-Fi，也通过 IPv6 拿到了地址（${v6List.take(2).joinToString("，")}" +
                        (if (v6Gw != null) "，IPv6 网关 $v6Gw" else "") +
                        "），但 IPv4 侧没有拿到地址/网关（当前 IPv4：${net?.ip?.ifEmpty { "空" } ?: "读取失败"}）。" +
                        "IPv6 走 SLAAC/DHCPv6 不依赖 DHCPv4，所以会出现「显示已连接、有 IPv6，却没有 IPv4」：纯 IPv4 的网站和 App 会打不开或很慢。" +
                        "常见于设备休眠唤醒后 DHCPv4 没重新协商、刚连上 Wi-Fi 时 DHCP 请求丢了、或路由器 DHCP 服务刚重启；重新连接 Wi-Fi 一般 1 秒内就能拿到 192.168.x.x 地址。"
                )
            )
        } else if (dhcpBroken) {
            r.findings.add(
                Finding(
                    Level.BAD, "没有拿到正常的网络地址",
                    "手机连上了 Wi-Fi，但从路由器拿不到有效 IP 或网关（当前 IP：${net?.ip?.ifEmpty { "空" } ?: "读取失败"}）。典型表现就是「连上 Wi-Fi 却上不了网」、时好时坏。"
                )
            )
        }

        // ---------- 2. 无线信号 ----------
        if (rssi < weakCut - 6) {
            r.findings.add(
                Finding(
                    Level.BAD, "无线信号太弱",
                    "当前 ${conn.band} 信号 ${rssi}dBm（${WifiProbe.signalLabel(rssi)}）。信号太弱时手机要不停重传，直接表现为网速慢、断断续续。"
                )
            )
        } else if (rssi < weakCut) {
            r.findings.add(
                Finding(
                    Level.WARN, "无线信号偏弱",
                    "当前 ${conn.band} 信号 ${rssi}dBm（${WifiProbe.signalLabel(rssi)}），离路由器偏远或中间遮挡较多。"
                )
            )
        } else if (rssi < goodCut) {
            r.findings.add(
                Finding(
                    Level.WARN, "无线信号一般",
                    "当前 ${conn.band} 信号 ${rssi}dBm（${WifiProbe.signalLabel(rssi)}），可以正常使用，但抗干扰余量不大。"
                )
            )
        }

        // ---------- 3. 手机 → 路由器（网关） ----------
        val gwLoss = gw != null && gw.lossPct >= 5
        // 2.4G 且信号不弱时，下面有专项说明（含丢包、延迟、外网跟随），这里不再重复报一条「手机到路由器丢包」
        val detailed24 = is24 && rssi >= weakCut && (gwProblem || gatewayOutage)
        if (!dhcpBroken && gw != null && !detailed24) {
            when {
                gw.lossPct >= 10 -> r.findings.add(
                    Finding(
                        Level.BAD, "手机到路由器之间严重丢包（${gw.lossPct}%）",
                        "连续测试网关 ${gw.sent} 次，丢了 ${gw.sent - gw.received} 次（平均延迟 ${fmt(gw.avgMs)}ms）。还没出路由器就已经丢包，问题在「手机 ↔ 路由器」这一跳（无线链路占大头），不是宽带出口。"
                    )
                )
                gw.lossPct >= 5 -> r.findings.add(
                    Finding(
                        Level.WARN, "手机到路由器之间有丢包（${gw.lossPct}%）",
                        "连续测试网关 ${gw.sent} 次，丢了 ${gw.sent - gw.received} 次（平均延迟 ${fmt(gw.avgMs)}ms）。手机到路由器的第一跳不稳定；第一跳通常是 Wi-Fi 无线（也可能经过 mesh 节点），不等于一定是网线坏了。"
                    )
                )
                gw.avgMs > 25.0 || gw.jitterMs > 20.0 -> {
                    // 2.4G 的高延迟下面会合并成一条专门说明，这里只处理 5G / 其它频段
                    if (!is24) r.findings.add(
                        Finding(
                            Level.WARN, "手机到路由器延迟/抖动偏高",
                            "平均延迟 ${fmt(gw.avgMs)}ms，抖动 ${fmt(gw.jitterMs)}ms（正常 Wi-Fi 到网关应在 10ms 以内、抖动很小）。"
                        )
                    )
                }
            }
        }

        // 信号不弱却丢包 / 延迟高：2.4G 时明确指向 2.4G 无线干扰与 5G 切换，不再把「环路」排在前面
        if (is24 && rssi >= weakCut && (gwProblem || gatewayOutage)) {
            val peerText = buildString {
                if (sameChannelAps.isNotEmpty()) append("同信道 ${conn.channel} 上有 ${sameChannelAps.size} 个较强周边 Wi-Fi")
                if (overlap24Aps.isNotEmpty()) {
                    if (isNotEmpty()) append("，")
                    append("相邻信道（重叠范围）还有 ${overlap24Aps.size} 个")
                }
                if (isEmpty()) append("周边同频干扰暂时不明显")
            }
            val rateText = if (conn.linkSpeed >= 200) {
                "协商速率 ${conn.linkSpeed}Mbps 说明 2.4G 开了 40MHz 频宽，会占住 1–5 共 5 个信道，更容易被邻居撞上。"
            } else ""
            val inetTail = if (inet != null && inet.reachable && inet.lossPct >= 5) {
                "外网 ping 也跟着丢 ${inet.lossPct}%，是同一条 2.4G 链路造成的，不是宽带出口问题。"
            } else ""
            val gwText = if (gw != null) {
                "到路由器丢包 ${gw.lossPct}%、平均 ${fmt(gw.avgMs)}ms、抖动 ${fmt(gw.jitterMs)}ms"
            } else {
                "监测时出现过连路由器都不通"
            }
            val fiveText = if (nearby5g.isNotEmpty()) {
                "同一位置能扫到 5G 信号：${nearby5g.take(2).joinToString("、") { "${it.ssid} ${it.rssi}dBm" }}；手机优先连 5G 通常就能解决。"
            } else {
                "这个位置暂时扫不到 5G 信号，说明 5G 覆盖不到位，重点看 mesh 节点摆放，而不是改光猫。"
            }
            r.findings.add(
                Finding(
                    Level.WARN, "手机连在 2.4G：无线这一段丢包/延迟高（不是光猫问题）",
                    "当前连接的是 2.4G（信道 ${conn.channel}），信号 ${rssi}dBm 本身不弱，但${gwText}。${peerText}。$rateText$fiveText$inetTail"
                )
            )
        } else if (gwLoss && rssi >= weakCut) {
            r.findings.add(
                Finding(
                    Level.WARN, "信号不弱却丢包：重点怀疑同信道干扰",
                    "当前 ${conn.band} 信号 ${rssi}dBm 属于正常范围，但到路由器仍然丢包。信号好还丢包，多半是同一信道上的 Wi-Fi 或电器干扰，或 mesh 节点切换；只有「插网线的设备也同时断流、部分设备拿不到地址」才需要再查网线环路。"
                )
            )
        }

        // ---------- 4. 路由器 → 外网 ----------
        var egressProblem = false
        if (inet != null && !dhcpBroken) {
            // 第一跳（手机 ↔ 路由器）本来就在丢包 / 高延迟 / 断流时，外网 ping 走的是同一条无线链路，
            // 丢包和延迟会跟着一起出现；归因到无线这一段，不再单独当「出口问题」重复报。
            val gwHealthy = gw == null || (!gwProblem && gw.reachable && !gatewayOutage)
            if (!gwHealthy) {
                // 已由前面「手机 ↔ 路由器 / 2.4G」的发现说明，这里不重复报
            } else if (!inet.reachable || inet.lossPct >= 10) {
                egressProblem = true
                r.findings.add(
                    Finding(
                        Level.BAD, "路由器到外网丢包严重（${inet.lossPct}%）",
                        "测试外网 ${PUBLIC_IP}：发送 ${inet.sent} 次收到 ${inet.received} 次。手机到路由器正常，但出了路由器就大量丢包，问题在光猫、宽带线路或运营商。"
                    )
                )
            } else if (inet.lossPct >= 5) {
                egressProblem = true
                r.findings.add(
                    Finding(
                        Level.WARN, "外网轻微丢包（${inet.lossPct}%）",
                        "手机到路由器正常，到外网 ${PUBLIC_IP} 丢了 ${inet.lossPct}%（平均延迟 ${fmt(inet.avgMs)}ms），看视频/网页时会有偶发卡顿，重点查光猫和宽带线路。"
                    )
                )
            } else if (inet.avgMs > 100) {
                egressProblem = true
                r.findings.add(
                    Finding(
                        Level.WARN, "外网延迟偏高（平均 ${fmt(inet.avgMs)}ms）",
                        "正常到 ${PUBLIC_IP} 应在 30ms 内，手机到路由器正常但外网超过 100ms，说明出口链路慢或拥塞。"
                    )
                )
            }
        }

        // ---------- 4b. 网页连接（IPv4 TCP / IPv6 / UDP 对照） ----------
        val tcp = s.tcp
        var natPattern = false
        var tcpBlocked = false
        if (tcp != null && tcp.ipv4Total > 0 && !dhcpBroken) {
            val fail = tcp.ipv4Fail
            if (fail > 0) {
                val failedLabels = tcp.ipv4.filter { !it.ok }.map { it.label }.distinct()
                val widespread = failedLabels.size >= 2
                if (!widespread) {
                    // 只有一个目标失败，多半是该网站/CDN 自身问题，不误报成家里网络故障
                    r.findings.add(
                        Finding(
                            Level.WARN, "个别网站连接失败（${failedLabels.joinToString("、")}）",
                            "共测 ${tcp.ipv4Total} 次外网 443 连接：成功 ${tcp.ipv4Ok} 次、超时 $fail 次，只有「${failedLabels.joinToString("、")}」失败，其它网站正常。更像是该网站/CDN 的局部问题，不一定是家里网络故障；如果所有设备都打不开这个网站，再单独排查它。"
                        )
                    )
                } else {
                    val icmpOk = inet != null && inet.reachable && inet.lossPct < 10
                    val gwTcpOk = tcp.gatewayOk == true
                    val v6Ok = tcp.ipv6?.ok == true
                    val udpOk = tcp.udpDnsOk == true
                    val partial = tcp.ipv4Ok > 0
                    val confirmed = gwTcpOk && icmpOk && (v6Ok || udpOk)
                    if (confirmed) natPattern = true else tcpBlocked = true

                    val level = if (tcp.ipv4Ok == 0 || fail * 2 >= tcp.ipv4Total) Level.BAD else Level.WARN
                    val head = when {
                        natPattern && partial -> "IPv4 网页连接间歇性失败（光猫/运营商 NAT 会话异常）"
                        natPattern -> "IPv4 网页连接全部失败（光猫/运营商 NAT 会话异常）"
                        partial -> "IPv4 网页连接间歇性失败"
                        else -> "IPv4 网页连接全部失败"
                    }
                    val detail = buildString {
                        append("共测试外网 TCP 443 连接 ${tcp.ipv4Total} 次（${failedLabels.joinToString("、")} 等目标）：成功 ${tcp.ipv4Ok} 次、超时 $fail 次（单次最长等 2.5 秒）。")
                        if (gwTcpOk) append("同一时间到路由器 TCP 正常；")
                        if (icmpOk) append("ping 外网丢包 ${inet?.lossPct}%、延迟正常；")
                        if (v6Ok) append("IPv6 网页连接正常；")
                        if (udpOk) append("IPv4 UDP 域名查询正常。")
                        if (natPattern) {
                            append("「ping 通、IPv6 通、UDP 通，唯独新建 IPv4 TCP 被丢弃」是光猫 NAT 会话表满或运营商侧会话限制的典型特征，Wi-Fi 和宽带线路本身没有断。")
                        } else {
                            append("ping 外网正常但网页 TCP 连接失败，先按光猫/宽带出口故障排查。")
                        }
                    }
                    r.findings.add(Finding(level, head, detail))
                    if (tcpBlocked) egressProblem = true
                }
            } else if (tcp.ipv4Ok > 0) {
                val avg = tcp.ipv4.filter { it.ok }.map { it.ms }.average()
                r.findings.add(
                    Finding(
                        Level.GOOD, "网页连接测试（IPv4 TCP）正常",
                        "共 ${tcp.ipv4Total} 次连接外网 443 端口全部成功，平均 ${fmt(avg)}ms；到路由器 TCP ${if (tcp.gatewayOk == true) "也正常" else "未确认"}。"
                    )
                )
            }
        }

        // ---------- 5. 双 NAT ----------
        val secondHop = s.secondHop
        val doubleNat = secondHop != null && secondHop.isNotEmpty() &&
            secondHop != net?.gateway && NetProbe.isPrivateIp(secondHop)
        if (doubleNat) {
            r.findings.add(
                Finding(
                    Level.WARN, "检测到两层路由（双 NAT）",
                    "数据先到 ${net?.gateway}（主路由），下一跳又经过 ${secondHop}（光猫）。光猫和主路由都在做路由转发，光猫的 NAT 表很小，连接数一多就容易卡顿、断流，也会让部分设备上不了网。"
                )
            )
        }

        // ---------- 5b. 代理 / VPN / MTU ----------
        val vpnOn = net?.vpn == true
        val proxyOn = net != null && net.httpProxy.isNotEmpty()
        val mtuSmall = net != null && net.mtu in 1..1399
        if (vpnOn) {
            r.findings.add(
                Finding(
                    Level.WARN, "当前网络启用了 VPN / 代理",
                    "手机当前活动网络走的是 VPN（或系统代理），延迟、DNS 解析和网页连接测试都会绕道 VPN 服务器，结果可能被掩盖或误判成家里网络问题。排查家庭网络时请先关闭 VPN / 网络加速类 App 再测。"
                )
            )
        } else if (proxyOn) {
            r.findings.add(
                Finding(
                    Level.WARN, "Wi-Fi 上设置了 HTTP 代理（${net?.httpProxy}）",
                    "当前 Wi-Fi 手动配置了代理服务器。代理慢、失效或只支持部分应用时，会出现「ping 正常但网页打不开 / 个别 App 连不上」，很像宽带故障；排查家庭网络时建议先把代理设为「无」。"
                )
            )
        }
        if (mtuSmall) {
            r.findings.add(
                Finding(
                    Level.WARN, "网络 MTU 偏小（${net?.mtu}）",
                    "当前网络 MTU 只有 ${net?.mtu} 字节（PPPoE 正常 1492，以太网/自动 1500）。MTU 太小会让部分网站、游戏、视频在加载时卡住或打不开；把路由器 WAN 口 MTU 改为自动 / 1492 / 1500 再测。"
                )
            )
        }

        // ---------- 6. DNS ----------
        var dnsBad = false
        if (dns != null && dns.total > 0) {
            if (dns.failed == dns.total) {
                dnsBad = true
                r.findings.add(
                    Finding(
                        Level.BAD, "域名解析（DNS）失败",
                        "连上了网络，但常用网址一个都解析不出来。设备能连 Wi-Fi 却打不开网页、App 提示无网络，很多就是 DNS 的问题。"
                    )
                )
            } else if (dns.failed > 0 || dns.worstMs > 800) {
                dnsBad = true
                r.findings.add(
                    Finding(
                        Level.WARN, "DNS 解析偏慢或偶尔失败",
                        "解析测试中失败 ${dns.failed} 个，最慢一次 ${dns.worstMs}ms。打开网页前会先卡一下。"
                    )
                )
            }
        }

        // 有 IPv6 地址但 IPv6 TCP 443 失败：有些 App 优先走 IPv6，失败回退会慢一拍
        val v6Fail = net != null && net.ipv6.isNotEmpty() && tcp?.ipv6 != null && !tcp.ipv6.ok
        if (v6Fail) {
            r.findings.add(
                Finding(
                    Level.WARN, "分配了 IPv6 地址，但 IPv6 连接失败",
                    "手机拿到了 IPv6 地址（${net?.ipv6?.firstOrNull() ?: ""}），但测试 IPv6 443 连接失败（${tcp?.ipv6?.error ?: "超时"}）。多数网站会回退到 IPv4，但部分 App 优先走 IPv6 时会先卡一下或个别应用连不上；可断电重启光猫和主路由后再测，仍有问题就在路由器关闭 IPv6。"
                )
            )
        }
        if (dnsHijacked) {
            r.findings.add(
                Finding(
                    Level.WARN, "DNS 可能被劫持（不存在的域名也被解析出了地址）",
                    "用一个必定不存在的随机域名做解析测试，正常情况下应该解析失败，但当前 DNS 返回了地址。常见于运营商 DNS 劫持/广告重定向，可能导致弹广告、打开错误页面或个别网站打不开；把 DNS 手动改为 223.5.5.5 和 119.29.29.29 再测。"
                )
            )
        }

        // ---------- 7. 系统联网检测 ----------
        if (net != null && !net.validated && inet != null && inet.reachable && inet.lossPct < 10 &&
            (dns == null || dns.failed < dns.total)
        ) {
            r.findings.add(
                Finding(
                    Level.WARN, "系统判定当前 Wi-Fi「不可上网」",
                    "手机系统自己做的联网检测没通过，但 ping 和 DNS 都正常。可能是某个网站不通、代理设置或系统误判；若设备确实上不了网，优先查光猫和 DNS。"
                )
            )
        }

        // ---------- 8. 信道干扰 ----------
        var dense2g = false
        var dense5g = false
        var peerCount = 0
        var overlapCount = 0
        var narrow5g = false
        var dfsNeedMove = false
        var rateLow5g = false
        var securityBad = false
        if (conn.channel > 0 && (s.aps.isNotEmpty() || wide24)) {
            peerCount = sameChannelAps.size
            overlapCount = overlap24Aps.size
            if (congested2g) {
                dense2g = true
                val wideText = if (wide24) {
                    "协商速率 ${conn.linkSpeed}Mbps 说明 2.4G 开了 40MHz 频宽，会占住 1–5 共 5 个信道，抗干扰差"
                } else ""
                val top = env?.interferers?.firstOrNull()
                val peerText = buildString {
                    if (env != null && env.interferers.isNotEmpty()) {
                        append("当前 2.4G 信道上有 ${env.sameCount} 个同信道、${env.overlapCount} 个重叠信道的周边 Wi-Fi")
                        if (top != null) append("，最强的是「${top.name}」${top.rssi}dBm（${top.kind}，占带宽 ${top.overlapPct}%）")
                    } else if (sameChannelAps.isNotEmpty() || overlap24Aps.isNotEmpty()) {
                        if (sameChannelAps.isNotEmpty()) append("同信道 ${conn.channel} 上有 ${sameChannelAps.size} 个较强周边 Wi-Fi")
                        if (overlap24Aps.isNotEmpty()) {
                            if (isNotEmpty()) append("，")
                            append("相邻信道（重叠范围）还有 ${overlap24Aps.size} 个")
                        }
                    }
                }
                val detail = when {
                    wideText.isNotEmpty() && peerText.isNotEmpty() -> "$wideText；而且$peerText"
                    wideText.isNotEmpty() ->
                        "$wideText；同一信道和相邻信道暂时没扫到明显邻居，但微波炉、蓝牙、邻居的突发信号都容易造成重传，延迟和抖动会明显变高"
                    peerText.isNotEmpty() -> peerText
                    else -> "周边同频干扰暂时不明显"
                }
                val tail = if (wide24) {
                    "2.4G 只有 1/6/11 三个互不重叠信道，40MHz 一开就横跨 5 个信道，更容易和邻居、电器撞车，造成延迟高、丢包和间歇断流；降到 20MHz 后虽然单设备速率低，但更稳。只连 2.4G 的智能家居受影响最大，手机有 5G 就优先用 5G。"
                } else {
                    "2.4G 只有 1/6/11 三个互不重叠信道，一起抢会造成延迟高、丢包和间歇断流；只连 2.4G 的智能家居设备最明显，手机有 5G 就优先用 5G。"
                }
                val note = env?.recommendNote?.let { " $it" } ?: ""
                r.findings.add(
                    Finding(
                        Level.WARN,
                        if (wide24) "2.4G 开了 40MHz 频宽：信道拥堵、抗干扰差" else "2.4G 信道拥堵",
                        "${detail}。${tail}${note}"
                    )
                )
            } else if (is5g && env != null && env.interferers.size >= 2) {
                dense5g = true
                val top = env.interferers.first()
                r.findings.add(
                    Finding(
                        Level.WARN, "5G 信道干扰较多",
                        "当前 5G 信道 ${conn.channel}（${env.widthLabel}）上有 ${env.sameCount} 个同信道、${env.overlapCount} 个重叠信道的较强周边 Wi-Fi，最强的是「${top.name}」${top.rssi}dBm（${top.kind}，占带宽 ${top.overlapPct}%）。${env.recommendNote}"
                    )
                )
            }
        }

        // ---------- 8a. mesh 节点漫游粘滞 ----------
        if (stickyNode && meshPeer != null) {
            val gap = meshPeer.rssi - conn.rssi
            val curNode = if (s.nodeName.isNotEmpty()) "「${s.nodeName}」" else "当前接入点"
            r.findings.add(
                Finding(
                    Level.WARN, "附近有更强的同一网络节点，但手机还连着较远的那个",
                    "手机当前连的是 ${curNode}（${conn.ssid}，${conn.rssi}dBm），但同一位置扫到同一网络的另一个节点（BSSID …${meshPeer.bssid.takeLast(8)}，信道 ${meshPeer.channel}，${meshPeer.widthMhz}MHz）信号 ${meshPeer.rssi}dBm，比当前强 ${gap}dB。手机很可能还“粘”在原节点上没切过去（漫游粘滞），并不是没有更好的信号。"
                )
            )
        }

        // ---------- 8b. 5G DFS / 频宽 / 协商速率 / 加密方式 ----------
        if (is5g && env != null) {
            if (ChannelAdvisor.isDfs5g(conn.channel)) {
                if (!env.recommendDfs && !env.currentOk) dfsNeedMove = true
                r.findings.add(
                    Finding(
                        Level.WARN, "5G 当前使用 DFS 雷达信道 ${conn.channel}",
                        "信道 ${conn.channel} 属于 DFS（雷达避让）信道，检测到雷达/气象雷达信号时路由器会被迫切换信道，表现为偶发瞬断 1–10 秒。若家里有这种情况，把 5G 固定到非 DFS 的 36–48 或 149–161。${env.recommendNote}"
                    )
                )
            }
            if (env.widthKnown && env.widthMhz in 20..40 && rssi >= -68) {
                narrow5g = true
                r.findings.add(
                    Finding(
                        Level.WARN, "5G 频宽只有 ${env.widthMhz}MHz",
                        "5G 信号 ${rssi}dBm 不弱，但链路只协商到 ${env.widthMhz}MHz 频宽，单设备速率会被限制（80MHz 才能跑满千兆宽带）。路由器 5G 频宽可能在「自动 / 20 / 40MHz」或信号波动时自动降频；固定为 80MHz 后再测。${env.recommendNote}"
                    )
                )
            }
        }
        val rateLow5gNow = is5g && rssi >= -62 && conn.linkSpeed in 1..400 && !narrow5g
        if (rateLow5gNow) {
            rateLow5g = true
            r.findings.add(
                Finding(
                    Level.WARN, "5G 信号好但协商速率偏低（${conn.linkSpeed}Mbps）",
                    "信号 ${rssi}dBm 属于强信号，但链路速率只有 ${conn.linkSpeed}Mbps，可能只协商到 20/40MHz、手机较旧或被干扰反复降速。确认路由器 5G 频宽设为 80MHz、信道选推荐值；若仍偏低，检查手机是否支持 80MHz / Wi-Fi 5 以上。${env?.recommendNote ?: ""}"
                )
            )
        } else if (is24 && rssi >= -60 && conn.linkSpeed in 1..72) {
            r.findings.add(
                Finding(
                    Level.WARN, "2.4G 信号强但协商速率偏低（${conn.linkSpeed}Mbps）",
                    "信号 ${rssi}dBm 很强，但协商速率只有 ${conn.linkSpeed}Mbps，可能路由器/手机只协商到 20MHz，或干扰导致反复降速。手机优先改连 5G；2.4G 留给智能家居并设为 20MHz。"
                )
            )
        }
        if (env != null && (env.securityKind == "open" || env.securityKind == "weak")) {
            securityBad = true
            if (env.securityKind == "open") {
                r.findings.add(
                    Finding(
                        Level.WARN, "当前 Wi-Fi 没有加密（开放网络）",
                        "当前连接的 Wi-Fi 是开放网络，附近任何人都能接入并占用你的带宽；在小米 Wi-Fi App 里给 Wi-Fi 设置 WPA2/WPA3 密码。"
                    )
                )
            } else {
                r.findings.add(
                    Finding(
                        Level.WARN, "Wi-Fi 使用了过时的加密方式（${env.security}）",
                        "WEP / TKIP 属于老旧加密，容易被破解，也会把速率限制在低位；在小米 Wi-Fi App → Wi-Fi 设置里把加密方式改为 WPA2/WPA3（AES/CCMP），并关闭 WPS。"
                    )
                )
            }
        }

        // ---------- 9. 连续监测结果 ----------
        if (mon != null) {
            if (mon.events.isNotEmpty()) {
                val gwDownEvents = mon.events.count { it.gatewayDown }
                val inetOnly = mon.events.count { !it.gatewayDown && it.internetDown }
                val tcpOnly = mon.events.count { it.tcpDown && !it.gatewayDown && !it.internetDown }
                if (tcpOnly > 0) natPattern = true
                val longest = mon.events.maxByOrNull { it.durationSec }
                val longestText = if (longest != null) "最长一次 ${longest.durationSec} 秒（${longest.at}）。" else ""
                if (tcpOnly > 0 && tcpOnly == mon.events.size) {
                    // 所有断流都是「ping 通、只有 IPv4 网页连接超时」：合并为一条，避免重复
                    r.findings.add(
                        Finding(
                            Level.BAD,
                            "监测期间出现 ${mon.events.size} 次「ping 通、网页打不开」断流",
                            "连续 ${mon.durationSec} 秒（${mon.totalRounds} 轮）发生 ${mon.events.size} 次断流，全部是 ping 正常、只有 IPv4 网页连接超时；$longestText IPv4 TCP 累计失败率 ${mon.tcpFailPct}%。这种「ping 正常、IPv6 正常，只有新的 IPv4 连接超时」是光猫 NAT 会话表满或运营商侧会话限制的典型表现，不是 Wi-Fi 弱或网线断。"
                        )
                    )
                } else {
                    val sb = StringBuilder()
                    sb.append("连续监测 ${mon.durationSec} 秒（${mon.totalRounds} 轮），发生 ${mon.events.size} 次断流：")
                    if (gwDownEvents > 0) sb.append("其中 ${gwDownEvents} 次连路由器都不通（问题在手机 ↔ 路由器的无线这一段，不是宽带出口）；")
                    if (inetOnly > 0) sb.append(" ${inetOnly} 次只有外网不通（出口问题）；")
                    if (tcpOnly > 0) sb.append(" ${tcpOnly} 次 ping 都正常、只有 IPv4 网页连接超时（光猫 NAT 会话表问题的典型特征）；")
                    if (roams.isNotEmpty()) sb.append(" 监测期间手机还在 mesh 节点之间切换了 ${roams.size} 次；")
                    sb.append(longestText)
                    if (gwDownEvents > 0 && is24) {
                        sb.append("当时手机连的是 2.4G，这类断流多半来自 2.4G 干扰或节点切换，不是光猫。")
                    }
                    r.findings.add(Finding(Level.BAD, "监测期间出现 ${mon.events.size} 次断流", sb.toString()))
                    if (gwDownEvents > 0 && roams.isNotEmpty()) {
                        r.findings.add(
                            Finding(
                                Level.WARN, "监测期间发生了 ${roams.size} 次 mesh 节点切换",
                                roams.joinToString("；") { "${it.at} 从「${it.from}」切到「${it.to}」" } +
                                    "。手机换节点时要重新关联，可能断 1–5 秒；如果断流时刻和切换基本吻合，优先优化 5G 覆盖和节点位置，而不是重启光猫。"
                            )
                        )
                    }
                    if (tcpOnly > 0) {
                        r.findings.add(
                            Finding(
                                Level.BAD, "抓到「ping 通、网页打不开」的 IPv4 断流",
                                "监测期间 IPv4 TCP 累计失败率 ${mon.tcpFailPct}%。这种「ping 正常、IPv6 正常，只有新的 IPv4 连接超时」是光猫 NAT 会话表满或运营商侧会话限制的典型表现，不是 Wi-Fi 弱或网线断。"
                            )
                        )
                    }
                }
            } else if (mon.totalRounds > 10) {
                if (mon.tcpFailPct >= 5) {
                    natPattern = true
                    r.findings.add(
                        Finding(
                            Level.WARN, "监测期间 IPv4 网页连接偶发超时（${mon.tcpFailPct}%）",
                            "连续 ${mon.durationSec} 秒（${mon.totalRounds} 轮）里 ping 测试正常，但有 ${mon.tcpFailPct}% 的轮次连不上外网 443 端口，属于「ping 通、网页打不开」的早期/间歇表现，重点怀疑光猫会话表。"
                        )
                    )
                } else {
                    r.findings.add(
                        Finding(
                            Level.GOOD, "监测期间未发现断流",
                            "连续 ${mon.durationSec} 秒（${mon.totalRounds} 轮）内，网关、外网 ping 和 IPv4 网页连接都保持连通，这个时段网络是好的。问题可能出现在其它时段或其它设备上。"
                        )
                    )
                }
                if (roams.isNotEmpty()) {
                    // 没抓到断流，但监测期间换过 mesh 节点，也值得单独提醒
                    r.findings.add(
                        Finding(
                            Level.WARN, "监测期间发生了 ${roams.size} 次 mesh 节点切换",
                            roams.joinToString("；") { "${it.at} 从「${it.from}」切到「${it.to}」" } +
                                "。期间没有记录到断流，但手机在节点之间来回切换会增加重连和延迟抖动；如果主卧经常体感卡顿，优先让手机连 5G 并检查次卧节点位置。"
                        )
                    )
                }
            }
        }

        // ---------- 判定总览 ----------
        // 严重项永远排在最前面，避免「注意」级条目挡住真正的问题
        r.findings.sortBy {
            when (it.level) {
                Level.BAD -> 0
                Level.WARN -> 1
                else -> 2
            }
        }
        val badList = r.findings.filter { it.level == Level.BAD }
        val warnList = r.findings.filter { it.level == Level.WARN }
        r.level = when {
            badList.isNotEmpty() -> Level.BAD
            warnList.isNotEmpty() -> Level.WARN
            else -> Level.GOOD
        }
        r.headline = when (r.level) {
            Level.BAD -> "发现问题：" + badList.first().title
            Level.WARN -> "有隐患：" + warnList.first().title
            else -> "当前网络正常"
        }
        computeLayers(s, r)

        // ---------- 建议步骤 ----------
        if (dhcpBroken) {
            if (ipv6Only) {
                r.actions.add(
                    Action(
                        "重新连接 Wi-Fi（先做这个）", "手机 WLAN 设置（电脑：断开后重新连接）",
                        "关闭 Wi-Fi 再打开，或开关一次飞行模式，重新连上后再测。电脑上也可以先执行 ipconfig /renew 重新申请 IPv4 地址。",
                        "重新连接会让设备完整重跑一次 DHCPv4，一般 1 秒内就能拿到 192.168.x.x 的地址和 IPv4 网关；IPv6 是独立的 SLAAC/DHCPv6，所以才会出现「有 IPv6、没 IPv4」。"
                    )
                )
                r.actions.add(
                    Action(
                        "如果休眠/待机唤醒后经常这样：关掉网卡省电并更新无线驱动",
                        "电脑：设备管理器 → 网络适配器 → 无线网卡 → 属性；手机：WLAN 高级设置",
                        "电脑上在网卡「电源管理」里取消勾选「允许计算机关闭此设备以节约电源」，并到网卡/主板官网更新无线驱动；手机上关闭 WLAN 的省电/休眠断开优化类选项后观察是否还复发。",
                        "唤醒后无线驱动先恢复了 IPv6，却漏掉了 DHCPv4 请求，表现就是「连上了、有 IPv6、没有 IPv4」，手动重连一次才恢复。"
                    )
                )
                r.actions.add(
                    Action(
                        "反复出现且重连也拿不到：重启光猫和主路由",
                        "光猫 + 厅里的小米 BE6500 Pro",
                        "两样都断电 30 秒再通电，等 2 分钟完全启动后再测。",
                        "如果重连也拿不到 IPv4，说明路由器的 DHCPv4 服务可能卡住，重启通常能恢复。"
                    )
                )
            } else {
                r.actions.add(
                    Action(
                        "重启光猫和主路由", "光猫 + 厅里的小米 BE6500 Pro",
                        "两样都断电 30 秒再通电，等 2 分钟完全启动后再测。",
                        "DHCP 分配卡死时，重启通常能恢复。"
                    )
                )
                r.actions.add(
                    Action(
                        "检查 DHCP 是否冲突或地址池太小", "光猫 / 小米 Wi-Fi App",
                        "确保光猫和主路由里只有一个在分配 IP；路由器的 DHCP 地址池至少留 50 个地址；顺便看看家里有没有另一个路由器也开着 DHCP。",
                        "两个 DHCP 服务器或地址池耗尽，会让设备间歇性拿不到地址，iPad 尤其容易出现「长时间上不了网」。"
                    )
                )
            }
        }

        if (rssi < weakCut) {
            r.actions.add(
                Action(
                    if (is5g) "换成 2.4G 或走近再测" else "走近路由器再测",
                    if (is5g) "手机 WLAN 设置 → 连接同一个路由器的 2.4G Wi-Fi" else "当前连接的 Wi-Fi",
                    if (is5g) "双频分离时手机不会自动从 5G 换到 2.4G。站在这里时手动连一下 2.4G 的 Wi-Fi 再测，或者走到离路由器更近的位置。"
                    else "走到离路由器更近、隔墙更少的位置再测一次。",
                    "5G 速度快但穿墙差，2.4G 穿墙好但速度慢。弱信号下手机反复重传，表现就是慢和卡。"
                )
            )
        }

        // ---------- 2.4G 优先动作：手机手动切 5G（比改光猫、查环路更对症） ----------
        var switch5gAdded = false
        fun addSwitch5gAction() {
            if (switch5gAdded) return
            switch5gAdded = true
            val ssidNames = nearby5g.map { it.ssid }.filter { it.isNotBlank() }.distinct().take(3)
            val nameHint = if (ssidNames.isNotEmpty()) {
                "列表里通常能看到 5G 名称：${ssidNames.joinToString("、")}（以小米 Wi-Fi App 里的名称为准）"
            } else {
                "5G 的 Wi-Fi 名称通常和 2.4G 不同，需要在 WLAN 列表里手动选"
            }
            val nodeHint = if (s.nodeName.isNotEmpty()) "当前连的是「${s.nodeName}」的 2.4G；" else ""
            r.actions.add(
                Action(
                    "手机手动改连 5G 的 Wi-Fi，再测一次（先做这个）",
                    "手机 WLAN 设置（不用改路由器）",
                    "双频分离时手机不会自动从 2.4G 切到 5G。打开手机 WLAN，找同一台路由器的 5G 名称：${nameHint}；输入密码连上后，回到本 App 再点「开始诊断」，对比「手机 ↔ 路由器」的丢包和平均延迟（理想是丢包 0%、平均 10ms 以内）。",
                    "${nodeHint}2.4G 穿墙好但只有 1/6/11 三个不重叠信道，周边 Wi-Fi、蓝牙、微波炉都在抢，信号 -55dBm 也可能被挤到延迟 30ms 以上、丢包。5G 信道多、干扰少，-65dBm 左右通常也比拥挤的 2.4G 稳。"
                )
            )
        }
        // 已确认是光猫 NAT 会话问题（ping 通、只有 TCP 超时）时，先重启光猫/改桥接，不要被 2.4G 建议抢到前面
        if (needSwitch5g && !natPattern) addSwitch5gAction()

        // 手机粘在较远的节点上，而同一网络有强得多的节点：先让手机切过去
        if (stickyNode && meshPeer != null && !natPattern) {
            val curNode = if (s.nodeName.isNotEmpty()) "「${s.nodeName}」" else "当前节点"
            r.actions.add(
                Action(
                    "让手机切到附近更强的 mesh 节点（BSSID …${meshPeer.bssid.takeLast(8)}）",
                    "手机 WLAN 设置（不用改路由器）",
                    "关闭手机 Wi-Fi 再打开，或走到更近的节点旁重连；回首页点连接卡片的「节点」行，确认 BSSID 变成 …${meshPeer.bssid.takeLast(8)}（信号 ${meshPeer.rssi}dBm）。如果总是粘着不切，在小米 Wi-Fi App 里确认该节点在线且为「有线连接」，并可尝试重启该节点。",
                    "同一网络的节点之间会共用信道，手机连着较远的 ${curNode}（${conn.rssi}dBm）而不是近处节点（${meshPeer.rssi}dBm），速率和延迟都会明显吃亏；切过去后信号通常能好 ${meshPeer.rssi - conn.rssi}dB。"
                )
            )
        }

        // ---------- Mesh 节点位置 / 切换 ----------
        var meshAdded = false
        fun addMeshAction() {
            if (meshAdded) return
            meshAdded = true
            val nodeText = if (s.nodeName.isNotEmpty()) {
                "当前手机连的是「${s.nodeName}」"
            } else {
                "当前接入点还没命名（回到首页，在连接卡片里点「节点」就能给它起名）"
            }
            val roamText = if (roams.isNotEmpty()) "连续监测期间接入点在节点之间切换了 ${roams.size} 次。" else ""
            r.actions.add(
                Action(
                    "检查手机连的是哪个 mesh 节点、次卧 AX3000T 摆在哪",
                    "首页连接卡片 → 节点；小米 Wi-Fi App → 网络拓扑",
                    "${nodeText}。${roamText}在小米 Wi-Fi App 里看手机当前挂的主路由还是次卧节点；如果这个位置 5G 信号弱或频繁换节点，把次卧 AX3000T 挪出柜子、离开地面、放高一点并靠近主卧门口，确认它显示「有线连接」。",
                    "mesh 换节点时手机会重新关联，可能断 1–5 秒；节点放在柜子里或地上，5G 穿墙后衰减快，手机就会退回拥挤的 2.4G。"
                )
            )
        }
        val need5gCoverageCheck = is24 && (gwProblem || gatewayOutage) && nearby5g.isEmpty()
        val need5gLossCheck = is5g && gw != null && gw.lossPct >= 10
        if (!natPattern && (roams.isNotEmpty() || need5gCoverageCheck || need5gLossCheck)) addMeshAction()

        if (egressProblem) {
            r.actions.add(
                Action(
                    "先重启光猫，再看现象", "电信光猫",
                    "光猫断电 30 秒再通电，等 2 分钟完全启动后再测。若恢复，说明光猫长时间运行后卡死或过热。",
                    "光猫本身是运营商设备，CPU 弱、散热差，24 小时开着容易在连接多时断流。"
                )
            )
            r.actions.add(
                Action(
                    "把手机/电脑直接插光猫测一次", "光猫的 LAN 口",
                    "用网线把电脑（或能连网线的设备）直接接到光猫 LAN 口，测速并 ping。若直连光猫也丢包/断流，问题在光猫或宽带线路本身。",
                    "这一步能把「光猫/宽带」和「你家路由器和内网」彻底分开。"
                )
            )
            r.actions.add(
                Action(
                    "联系电信报修，查光衰/线路", "打 10000 号或联系装维",
                    "说明「间歇性断网、丢包、网速慢」，请上门检查光衰、光纤和光猫，必要时更换光猫。",
                    "光衰过大、光纤弯折或光猫老化都会造成间歇断流，自己这边怎么调路由都没用。"
                )
            )
        }

        var bridgeAdded = false
        fun addBridgeAction() {
            if (bridgeAdded) return
            bridgeAdded = true
            r.actions.add(
                Action(
                    "把光猫改成桥接，由小米主路由拨号（推荐）",
                    "打 10000 号让电信改桥接，或装维上门改；然后在小米 Wi-Fi App 里拨号",
                    "① 向电信申请「光猫改桥接，由用户路由器拨号」（可打 10000 或找装维）。② 改好后，在小米 Wi-Fi App 里填宽带账号和密码（PPPoE）拨号上网。③ 改完确认主路由能上网、mesh 子路由仍显示有线连接。④ 重要：桥接后光猫其余 LAN 口不能再上网，插在光猫上的主卧投影仪网线要改插到主路由的 LAN 口（口不够就加一个千兆小交换机），投影仪不用改设置。",
                    "去掉光猫这一层 NAT，把 NAT 会话表交给性能更强的小米主路由，从根上减少这类断流。"
                )
            )
        }

        // 正在断流（natPattern）时先给「立刻能恢复」的动作；改桥接是根治，排在后面
        if (doubleNat && !natPattern) {
            addBridgeAction()
        }

        if (natPattern) {
            if (!egressProblem) {
                r.actions.add(
                    Action(
                        "立刻重启光猫（只重启光猫，不要只重启小米路由）",
                        "电信光猫电源",
                        "光猫断电 30 秒再通电，等 2 分钟完全启动后再测。若马上恢复，基本就是光猫 NAT 会话表满了。",
                        "这类故障的特点是 ping 正常、IPv6 正常，只有新的 IPv4 网页连接超时；重启光猫清空 NAT 会话表后会立刻恢复。"
                    )
                )
            }
            r.actions.add(
                Action(
                    "限制 NAS / 下载机的连接数",
                    "NAS 上的下载、同步软件（qBittorrent、迅雷、网盘同步、Docker 等）",
                    "把最大连接数限制到 200～300 左右，暂停不必要的 P2P/同步任务，观察一两天看是否还复发。",
                    "NAS 24 小时挂着大量连接，最容易把光猫的 NAT 会话表占满；表满后全家所有设备的新网页连接都会超时，iPad 也会连不上网。"
                )
            )
            addBridgeAction()
            r.actions.add(
                Action(
                    "打 10000 报障：查光猫会话表 / 运营商侧会话限制",
                    "中国电信 10000 号或装维师傅",
                    "跟客服说：「重启光猫后正常，过一段时间又出现 IPv4 新建连接间歇性超时；同一时间 ping、IPv6、UDP 都正常，网关和光猫管理页也能打开，请查光猫会话表或局端会话限制」。",
                    "如果限制连接数、改桥接后仍然复发，问题可能在光猫硬件老化或运营商侧，需要他们检测或更换光猫。"
                )
            )
        }

        if (dnsBad || dnsHijacked) {
            r.actions.add(
                Action(
                    if (dnsHijacked && !dnsBad) "把 DNS 改成 223.5.5.5 和 119.29.29.29（防劫持）" else "把 DNS 改成 223.5.5.5 和 119.29.29.29",
                    "小米 Wi-Fi App → 常用设置 → 上网设置 → DNS",
                    "把 DNS 设为手动：首选 223.5.5.5（阿里），备用 119.29.29.29（腾讯），保存。",
                    "运营商默认 DNS 偶发超时或劫持会让网页打不开、弹广告、提示无网络；公共 DNS 更稳定。"
                )
            )
        }

        if (vpnOn) {
            r.actions.add(
                Action(
                    "排查时先关闭 VPN / 网络加速类 App", "手机设置 → VPN / 代理",
                    "断开 VPN 或关闭网络加速类 App，回到本 App 重新诊断一次。",
                    "VPN 会让延迟、DNS 和网页连接测试绕道 VPN 服务器，掩盖真实的 Wi-Fi / 宽带问题。"
                )
            )
        } else if (proxyOn) {
            r.actions.add(
                Action(
                    "关闭 Wi-Fi 的 HTTP 代理", "手机 WLAN → 当前 Wi-Fi → 修改网络 → 代理",
                    "把代理改为「无」，保存后重新连接再测。",
                    "代理服务器慢或失效时，ping 正常但网页打不开、个别 App 连不上，很像宽带故障。"
                )
            )
        }
        if (mtuSmall) {
            r.actions.add(
                Action(
                    "检查路由器 MTU 设置", "小米 Wi-Fi App → 上网设置（WAN 口）",
                    "把 WAN 口 MTU 改为「自动」或 1492（PPPoE）/ 1500（DHCP），保存后重新诊断。",
                    "MTU 过小会让部分网站、游戏、视频在握手阶段卡住；PPPoE 标准是 1492。"
                )
            )
        }

        if (dense2g) {
            val peerTip = if (peerCount > 0 || overlapCount > 0) {
                buildString {
                    if (peerCount > 0) append("当前 2.4G 信道 ${conn.channel} 有 $peerCount 个同信道 Wi-Fi，")
                    if (overlapCount > 0) append("另有 $overlapCount 个周边 Wi-Fi 在相邻信道重叠干扰，")
                }
            } else "同一信道暂未扫到明显邻居，"
            val wideTip = if (wide24) "协商速率 ${conn.linkSpeed}Mbps 说明是 40MHz 频宽，会占住 1–5 信道，先改频宽为 20MHz；" else ""
            val rec24 = env?.takeIf { it.band == "2.4G" && it.recommendChannel > 0 }
            val recSame = rec24 != null && rec24.recommendChannel == conn.channel
            val title = when {
                rec24 == null -> "把 2.4G 改成 6 或 11、频宽降到 20MHz（留给智能家居）"
                recSame -> "把 2.4G 频宽降到 20MHz（信道 ${rec24.recommendChannel} 已是最优）"
                else -> "把 2.4G 改成信道 ${rec24.recommendChannel}、频宽降到 20MHz（留给智能家居）"
            }
            val how = buildString {
                append(peerTip)
                append(wideTip)
                if (rec24 != null && rec24.totalSameBand > 0) append(rec24.recommendNote)
                else append("信道选 6 或 11 里周边最少的。")
            }
            r.actions.add(
                Action(
                    title,
                    "小米 Wi-Fi App → Wi-Fi 设置 → 2.4G",
                    how,
                    "手机已经切 5G 后，2.4G 留给智能家居/扫地机等只支持 2.4G 的设备；20MHz 不与邻信道重叠，虽然单设备速率低，但延迟稳、不容易掉线。"
                )
            )
        } else if (dense5g) {
            val plan = env
            val how = if (plan != null) {
                "当前 5G 有 ${plan.interferers.size} 个同频/重叠干扰（同信道 ${plan.sameCount}、重叠 ${plan.overlapCount}）。把频宽设为 80MHz；${plan.recommendNote}"
            } else {
                "当前 5G 信道 ${conn.channel} 有 $peerCount 个较强 Wi-Fi。频宽设为 80MHz，信道选 36-48 或 149-161 里周边最少的一个。"
            }
            r.actions.add(
                Action(
                    "5G 改用低干扰信道并把频宽降到 80MHz", "小米 Wi-Fi App → Wi-Fi 设置 → 5G",
                    how,
                    "160MHz 频宽覆盖差、更容易受干扰；80MHz 更稳，日常速度基本无感。"
                )
            )
        }
        if (dfsNeedMove && env != null && !dense5g) {
            r.actions.add(
                Action(
                    "5G 换到非 DFS 信道（${env.recommendSpan}）", "小米 Wi-Fi App → Wi-Fi 设置 → 5G",
                    env.recommendNote,
                    "DFS 信道遇到雷达/气象雷达检测会被动切换信道，表现为偶发瞬断 1–10 秒；36–48、149–161 属于非 DFS 信道，更稳。"
                )
            )
        }
        if (narrow5g && env != null && !dense5g) {
            r.actions.add(
                Action(
                    "把 5G 频宽设为 80MHz", "小米 Wi-Fi App → Wi-Fi 设置 → 5G",
                    "频宽从「自动 / 20 / 40MHz」改为 80MHz。${env.recommendNote}",
                    "80MHz 是覆盖与速度的平衡点：隔墙比 160MHz 稳，速率又足够跑满千兆宽带。"
                )
            )
        }
        if (rateLow5g && !dense5g && !narrow5g) {
            r.actions.add(
                Action(
                    "检查 5G 频宽与信道设置", "小米 Wi-Fi App → Wi-Fi 设置 → 5G",
                    "确认频宽设为 80MHz（不要停在 20/40MHz 或自动降速）。${env?.recommendNote ?: ""}",
                    "5G 信号强却只有 ${conn.linkSpeed}Mbps 协商速率，说明空口没跑满；固定 80MHz 并选干净信道通常能直接提速。"
                )
            )
        }
        if (securityBad && env != null) {
            r.actions.add(
                Action(
                    if (env.securityKind == "open") "给 Wi-Fi 设置 WPA2/WPA3 密码" else "把 Wi-Fi 加密改为 WPA2/WPA3（AES）",
                    "小米 Wi-Fi App → Wi-Fi 设置 → 加密方式",
                    if (env.securityKind == "open") "加密方式选「WPA2/WPA3 个人版」并设置 12 位以上密码，不要选「不加密」；只支持 WPA2 的智能家居可开 WPA2 兼容模式。"
                    else "加密方式改为 WPA2/WPA3（AES/CCMP），不要选 WEP 或 TKIP；如有智能家居连不上，打开 WPA2/WPA3 兼容模式。",
                    "WEP / TKIP 等旧加密很容易被破解，还可能被邻居蹭网、拖慢网速；开放网络更是任何人都能接入。"
                )
            )
        }

        // ---------- 进一步排查 ----------
        if (r.level == Level.GOOD) {
            r.extraActions.add(
                Action(
                    "如果问题只是偶尔出现：用「连续监测」测 3 分钟", "本 App 的「连续监测 3 分钟」按钮",
                    "站在经常出问题的位置，点连续监测，正常用手机，结束后看它有没有抓到断流、断在哪一层。",
                    "单次 30 秒的诊断可能刚好赶上网络正常的时段。"
                )
            )
            r.extraActions.add(
                Action(
                    "如果只有 iPad 上不了、别的设备正常：看 iPad 的 Wi-Fi 设置", "iPad → 设置 → 无线局域网 → 点你家 Wi-Fi 右边的 i",
                    "关闭「私有 Wi-Fi 地址」和「限制 IP 地址跟踪」，点「忽略此网络」后重新连接；再试一次 2.4G 的 Wi-Fi。",
                    "iPad 的私有地址/随机 MAC 有时会被路由器 DHCP 或家长控制拦下，表现为长时间连上却没网、偶尔又能用。"
                )
            )
        }
        if (r.level != Level.GOOD) {
            r.extraActions.add(
                Action(
                    "调完后再诊断一次对比", "本 App",
                    "每改一项就重新点一次「开始诊断」，看对应的问题是否消失。",
                    "一次只改一项，才能知道哪一步真正起了作用。"
                )
            )
        }
        if (v6Fail) {
            r.extraActions.add(
                Action(
                    "IPv6 已分配但连不上：重启光猫 / 主路由，或在路由器关闭 IPv6",
                    "光猫 + 小米主路由；小米 Wi-Fi App → IPv6 设置",
                    "先断电重启光猫和主路由再测；仍然失败就在路由器里关闭 IPv6，只保留 IPv4 再观察。",
                    "部分 App 会优先尝试 IPv6，失败后再回退 IPv4，表现为打开慢一拍或个别应用连不上；关闭 IPv6 不影响正常上网。"
                )
            )
        }
        if (gwLoss || gatewayOutage || gwSlow) {
            r.extraActions.add(
                Action(
                    "如果插网线的设备也同时断：才需要查环路 / 网线", "交换机、NAS 双网口、主路由 ↔ 次卧 AX3000T 的网线",
                    "只有「有线、无线设备一起断流，或部分设备拿不到地址」才像环路：NAS 两个网口应接同一台交换机（DX4600 双口可同时用）；交换机只留一根线接主路由；光猫到主卧的线另一头只接投影仪一台。网线松动则表现为固定位置、固定设备一直丢包，可以把这根线换一根确认好的线试。",
                    "单路 Wi-Fi 丢 7%、延迟 39ms 而网页 TCP 全部正常，更像 2.4G 干扰或 mesh 切换，不像广播风暴；广播风暴会让全家有线无线一起瘫。"
                )
            )
        } else if (r.level == Level.GOOD && mon == null) {
            r.extraActions.add(
                Action(
                    "反复断断续续时，再查环路", "交换机、NAS 双网口",
                    "确认没有两条网线绕成一个圈：NAS 的两个网口只接同一台交换机；交换机只保留一根线接主路由；光猫到主卧的线只接投影仪一台设备。",
                    "广播风暴的典型症状是时快时慢、间歇断网、部分设备拿不到地址；单路 Wi-Fi 偶发卡顿更常见的原因是 2.4G 干扰或节点切换。"
                )
            )
        }

        r.text = buildText(r, s)
        return r
    }

    /**
     * 把一次探测结果归纳成「四层体检」：直接告诉用户问题出在哪一层。
     * 1 手机↔路由器（无线/地址） 2 路由器↔外网（ping） 3 网页连接（IPv4 TCP） 4 域名解析（DNS）。
     */
    private fun computeLayers(s: Snapshot, r: Report) {
        val conn = s.conn
        if (conn == null) {
            listOf("手机 ↔ 路由器", "路由器 ↔ 外网", "网页连接", "域名解析").forEach {
                r.layers.add(LayerCheck(it, Level.GOOD, false, "未测"))
            }
            r.summary = "先连上家里的 Wi-Fi，再开始诊断。"
            return
        }
        val net = s.net
        val gw = s.gatewayPing
        val inet = s.internetPing
        val tcp = s.tcp
        val dns = s.dns
        val rssi = conn.rssi
        val is5g = conn.band == "5G"
        val weakCut = if (is5g) -72 else -70
        val monitor = s.monitor

        // 1. 手机 ↔ 路由器
        val ipv4Missing = net != null && (net.ip.isEmpty() || net.ip.startsWith("169.254."))
        val ipv6Only = ipv4Missing && net?.ipv6?.isNotEmpty() == true
        val dhcpBroken = net == null || ipv4Missing || net.gateway.isEmpty()
        val gwDownEvents = monitor?.events?.count { it.gatewayDown } ?: 0
        val l1: LayerCheck = when {
            ipv6Only -> LayerCheck("手机 ↔ 路由器", Level.BAD, true, "只有 IPv6，未拿到 IPv4（DHCPv4 未完成）")
            dhcpBroken -> LayerCheck("手机 ↔ 路由器", Level.BAD, true, "没拿到 IP / 网关")
            rssi < weakCut - 6 -> LayerCheck("手机 ↔ 路由器", Level.BAD, true, "信号 ${rssi}dBm 过弱")
            gw != null && (gw.lossPct >= 30 || gw.avgMs > 150) ->
                LayerCheck("手机 ↔ 路由器", Level.BAD, true, "丢包 ${gw.lossPct}% · 平均 ${fmt(gw.avgMs)}ms")
            rssi < weakCut -> LayerCheck("手机 ↔ 路由器", Level.WARN, true, "信号 ${rssi}dBm 偏弱")
            gw != null && gw.lossPct >= 5 ->
                LayerCheck("手机 ↔ 路由器", Level.WARN, true, "丢包 ${gw.lossPct}% · 信号 ${rssi}dBm")
            gwDownEvents > 0 ->
                LayerCheck("手机 ↔ 路由器", Level.WARN, true, "${conn.band} · 监测中断流 $gwDownEvents 次")
            gw != null && gw.avgMs > 25 ->
                LayerCheck("手机 ↔ 路由器", Level.WARN, true, "${conn.band} · 平均延迟 ${fmt(gw.avgMs)}ms")
            else -> LayerCheck("手机 ↔ 路由器", Level.GOOD, true, "信号 ${rssi}dBm · 丢包 ${gw?.lossPct ?: 0}%")
        }

        // 2. 路由器 ↔ 外网
        val gwLossy = gwDownEvents > 0 || (gw != null && (gw.lossPct >= 5 || gw.avgMs > 25.0 || gw.jitterMs > 20.0))
        val l2: LayerCheck = when {
            inet == null -> LayerCheck("路由器 ↔ 外网", Level.GOOD, false, "未测")
            // 第一跳已经丢包/高延迟/断流时，外网 ping 的丢包和延迟是跟着无线链路走的，不单独判成出口问题
            gwLossy && (inet.lossPct >= 5 || inet.avgMs > 200) && inet.lossPct < 50 ->
                LayerCheck("路由器 ↔ 外网", Level.GOOD, true, "跟随第一跳 · 归到无线")
            inet.lossPct >= 10 ->
                LayerCheck("路由器 ↔ 外网", Level.BAD, true, "丢包 ${inet.lossPct}% · 平均 ${fmt(inet.avgMs)}ms")
            inet.lossPct >= 5 || inet.avgMs > 100 ->
                LayerCheck("路由器 ↔ 外网", Level.WARN, true, "丢包 ${inet.lossPct}% · 平均 ${fmt(inet.avgMs)}ms")
            else -> LayerCheck("路由器 ↔ 外网", Level.GOOD, true, "丢包 ${inet.lossPct}% · 平均 ${fmt(inet.avgMs)}ms")
        }

        // 3. 网页连接（IPv4 TCP，并对比 IPv6 / UDP）
        val l3: LayerCheck = when {
            tcp != null && tcp.ipv4Total > 0 -> {
                val fails = tcp.ipv4Total - tcp.ipv4Ok
                when {
                    tcp.ipv4Ok == 0 -> LayerCheck("网页连接", Level.BAD, true, "IPv4 连接 0/${tcp.ipv4Total} 成功")
                    fails > 0 -> LayerCheck("网页连接", Level.WARN, true, "IPv4 连接 ${tcp.ipv4Ok}/${tcp.ipv4Total} 成功")
                    else -> LayerCheck("网页连接", Level.GOOD, true, "IPv4 连接 ${tcp.ipv4Ok}/${tcp.ipv4Total} 成功")
                }
            }
            monitor != null -> {
                val p = monitor.tcpFailPct
                when {
                    p >= 50 -> LayerCheck("网页连接", Level.BAD, true, "监测中失败率 $p%")
                    p > 0 -> LayerCheck("网页连接", Level.WARN, true, "监测中失败率 $p%")
                    else -> LayerCheck("网页连接", Level.GOOD, true, "监测中全部成功")
                }
            }
            else -> LayerCheck("网页连接", Level.GOOD, false, "未测")
        }

        // 4. 域名解析
        val l4: LayerCheck = when {
            dns == null || dns.results.isEmpty() -> LayerCheck("域名解析", Level.GOOD, false, "未测")
            dns.failed == dns.total -> LayerCheck("域名解析", Level.BAD, true, "全部解析失败")
            dns.failed > 0 -> LayerCheck("域名解析", Level.WARN, true, "${dns.total - dns.failed}/${dns.total} 正常")
            else -> {
                val ok = dns.results.filter { it.ok }
                val avg = if (ok.isNotEmpty()) ok.map { it.ms }.average().roundToInt() else 0
                LayerCheck("域名解析", Level.GOOD, true, "${ok.size}/${dns.total} 正常 · 约 ${avg}ms")
            }
        }
        r.layers.add(l1)
        r.layers.add(l2)
        r.layers.add(l3)
        r.layers.add(l4)

        val badNames = r.layers.filter { it.known && it.status == Level.BAD }.map { it.name }
        val warnNames = r.layers.filter { it.known && it.status == Level.WARN }.map { it.name }
        r.summary = when (r.level) {
            Level.BAD -> when {
                badNames.isNotEmpty() ->
                    "4 层检查：${badNames.joinToString("、")}异常" + if (badNames.size < 4) "，其余正常。" else "。"
                warnNames.isNotEmpty() ->
                    if (monitor != null && monitor.events.isNotEmpty()) {
                        "${warnNames.joinToString("、")}有隐患，其余正常；监测期间还抓到短时断流，按下面步骤处理。"
                    } else {
                        "${warnNames.joinToString("、")}有隐患，其余正常；有严重项，按下面步骤处理。"
                    }
                else -> "检查没有全部通过，按下面的步骤处理。"
            }
            Level.WARN -> if (warnNames.isNotEmpty()) {
                "${warnNames.joinToString("、")}有隐患，其余正常。"
            } else {
                "总体可用，有 1 项需要注意。"
            }
            else -> "4 层检查全部通过，无线、宽带和网页连接都正常。"
        }
    }

    private fun buildText(r: Report, s: Snapshot): String {
        val sb = StringBuilder()
        sb.append("诊断时间：${s.timeLabel}\n\n")

        if (r.findings.isNotEmpty()) {
            sb.append("诊断结果\n")
            r.findings.forEachIndexed { i, f ->
                val tag = when (f.level) {
                    Level.BAD -> "严重"
                    Level.WARN -> "注意"
                    Level.GOOD -> "正常"
                }
                sb.append("${i + 1}. [$tag] ${f.title}\n   ${f.detail}\n")
            }
            sb.append("\n")
        }

        if (r.actions.isNotEmpty()) {
            sb.append("建议步骤（按顺序做，每改一项再测一次）\n")
            r.actions.forEachIndexed { i, a ->
                sb.append("${i + 1}. ${a.title}\n")
                sb.append("   在哪：${a.where}\n")
                sb.append("   怎么做：${a.how}\n")
                sb.append("   为什么：${a.why}\n")
            }
            sb.append("\n")
        } else if (r.level == Level.GOOD) {
            sb.append("这次测量没有发现需要立刻处理的问题，不用改设置。\n\n")
        }

        if (r.extraActions.isNotEmpty()) {
            sb.append("进一步排查（如果问题还反复出现）\n")
            r.extraActions.forEachIndexed { i, a ->
                sb.append("${i + 1}. ${a.title}\n")
                sb.append("   在哪：${a.where}\n")
                sb.append("   怎么做：${a.how}\n")
                sb.append("   为什么：${a.why}\n")
            }
            sb.append("\n")
        }

        sb.append("本次测量数据\n")
        s.conn?.let { c ->
            val std = if (c.standard.isNotEmpty()) " / ${c.standard}" else ""
            sb.append("连接：${c.ssid.ifEmpty { "(隐藏网络)" }}（${c.bssid.takeLast(8)}）/ ${c.band} / 信道 ${c.channel} / 信号 ${c.rssi}dBm（${WifiProbe.signalLabel(c.rssi)}）/ 协商速率 ${c.linkSpeed}Mbps$std\n")
            sb.append("接入点：${s.nodeName.ifEmpty { "未命名（可在 App 首页给它标记节点名）" }}（BSSID ${c.bssid.uppercase()}$std）\n")
            if (c.band == "2.4G") {
                val near5 = s.aps.filter { it.band == "5G" && it.ssid.isNotBlank() && it.rssi >= -80 }
                    .sortedByDescending { it.rssi }.take(4)
                if (near5.isNotEmpty()) {
                    sb.append("同一位置扫到的 5G 信号：" + near5.joinToString("、") { "${it.ssid} ${it.rssi}dBm（信道 ${it.channel}）" } + "\n")
                } else {
                    sb.append("同一位置扫到的 5G 信号：无（5G 覆盖不到这里）\n")
                }
            }
        }
        r.env?.let { e ->
            val sec = if (e.security.isNotEmpty()) "，加密方式：${e.security}" else ""
            sb.append("信道环境：${e.band} 信道 ${e.channel}（${e.widthLabel}$sec），同频段周边 Wi-Fi ${e.totalSameBand} 个\n")
            sb.append("  当前信道干扰：同信道 ${e.sameCount} 个，重叠信道 ${e.overlapCount} 个")
            if (e.strongestRssi != 0) sb.append("，最强 ${e.strongestRssi}dBm")
            sb.append("，当前干扰分 ${String.format(Locale.US, "%.1f", e.currentScore)}\n")
            if (e.sameApSsids.isNotEmpty()) {
                sb.append("  同一路由器的其它 SSID：${e.sameApSsids.joinToString("、")}（共享该信道，不计入干扰）\n")
            }
            if (e.meshPeers.isNotEmpty()) {
                val peers = e.meshPeers.joinToString("、") {
                    "BSSID …${it.bssid.takeLast(8)} ${it.rssi}dBm 信道 ${it.channel} ${it.widthMhz}MHz"
                }
                sb.append("  同一网络的其它节点（mesh）：${peers}（属自家网络，不计入干扰）\n")
            }
            if (e.interferers.isEmpty()) {
                sb.append("  当前信道未扫到明显干扰源\n")
            } else {
                sb.append("  干扰源：\n")
                e.interferers.take(10).forEach { i ->
                    val std = if (i.standard.isNotEmpty()) " ${i.standard}" else ""
                    val tailBssid = if (i.bssid.isNotEmpty()) " BSSID …${i.bssid.takeLast(8)}" else ""
                    sb.append("    - ${i.name} ${i.rssi}dBm 信道${i.channel} ${i.widthMhz}MHz$std（${i.kind}，占带宽 ${i.overlapPct}%）$tailBssid\n")
                }
                if (e.interferers.size > 10) sb.append("    …另有 ${e.interferers.size - 10} 个较弱干扰源\n")
            }
            sb.append("  信道建议：${e.recommendNote}\n")
        }
        s.net?.let { n ->
            val dnsText = n.dns.joinToString("，").ifEmpty { "无" }
            val ipv4Missing = n.ip.isEmpty() || n.ip.startsWith("169.254.")
            val ipv6Only = ipv4Missing && n.ipv6.isNotEmpty()
            if (ipv6Only) {
                sb.append("地址：只有 IPv6，未获取到 IPv4 地址（DHCPv4 未完成）→ IPv4 网关 -，DNS $dnsText，MTU ${n.mtu}\n")
            } else {
                sb.append("地址：${n.ip.ifEmpty { "-" }}/${n.prefixLength} → 网关 ${n.gateway.ifEmpty { "-" }}，DNS $dnsText，MTU ${n.mtu}\n")
            }
            val v6Text = if (n.ipv6.isEmpty()) "未分配" else n.ipv6.joinToString("，")
            val v6Gw = if (n.ipv6Gateway.isNotEmpty()) "（默认网关 ${n.ipv6Gateway}）" else ""
            sb.append("IPv6 地址：$v6Text$v6Gw\n")
            val flags = buildString {
                if (n.httpProxy.isNotEmpty()) append("，HTTP 代理 ${n.httpProxy}")
                if (n.vpn) append("，VPN 已启用")
            }
            sb.append("系统联网检测：${if (n.validated) "通过" else "未通过"}${if (flags.isNotEmpty()) "（$flags）" else ""}\n")
        }
        if (s.dnsHijack) sb.append("DNS 劫持检测：不存在的随机域名被解析出了地址（可疑）\n") else sb.append("DNS 劫持检测：正常（不存在的域名解析失败）\n")
        s.gatewayPing?.let {
            sb.append("手机→路由器：丢包 ${it.lossPct}%，平均 ${fmt(it.avgMs)}ms，抖动 ${fmt(it.jitterMs)}ms（${it.received}/${it.sent}）\n")
        }
        s.internetPing?.let {
            sb.append("路由器→外网（${it.host}）：丢包 ${it.lossPct}%，平均 ${fmt(it.avgMs)}ms，抖动 ${fmt(it.jitterMs)}ms（${it.received}/${it.sent}）\n")
        }
        s.dns?.let {
            sb.append("DNS 解析：")
            if (it.results.isEmpty()) {
                sb.append("未测\n")
            } else {
                sb.append(it.results.joinToString("；") { d ->
                    "${d.domain} ${if (d.ok) "${d.ms}ms" else "失败"}"
                } + "\n")
            }
        }
        s.tcp?.let { t ->
            val okMs = t.ipv4.filter { it.ok }.map { it.ms }
            sb.append("IPv4 TCP 443：成功 ${t.ipv4Ok}/${t.ipv4Total}")
            if (okMs.isNotEmpty()) sb.append("，成功时平均 ${fmt(okMs.average())}ms")
            sb.append("\n")
            t.ipv4.groupBy { it.label }.forEach { (label, list) ->
                val ok = list.count { it.ok }
                sb.append("   $label（${list.first().host}）：$ok/${list.size} 成功")
                val fails = list.filter { !it.ok }
                if (fails.isNotEmpty()) sb.append("；失败 ${fails.size} 次（${fails.first().error}）")
                sb.append("\n")
            }
            sb.append("   到路由器 TCP 80：${when (t.gatewayOk) { true -> "成功 ${t.gatewayMs}ms"; false -> "失败/超时"; null -> "未测" }}\n")
            val v6 = t.ipv6
            if (v6 != null) {
                sb.append("   IPv6 TCP 443：${if (v6.ok) "成功 ${v6.ms}ms" else "失败（${v6.error}）"}\n")
            } else if (s.net?.ipv6.isNullOrEmpty()) {
                sb.append("   IPv6 TCP 443：当前网络未分配 IPv6 地址，未测\n")
            } else {
                sb.append("   IPv6 TCP 443：测试超时\n")
            }
            t.udpDnsOk?.let { u ->
                sb.append("   IPv4 UDP DNS（223.5.5.5:53）：${if (u) "成功" else "失败/超时"}\n")
            }
        }
        s.secondHop?.let { sb.append("路由下一跳：$it\n") }
        s.monitor?.let { m ->
            sb.append("连续监测：${m.durationSec} 秒，${m.totalRounds} 轮，网关失败率 ${m.gatewayFailPct}%，外网 ping 失败率 ${m.internetFailPct}%，IPv4 TCP 失败率 ${m.tcpFailPct}%\n")
            m.events.forEach { e ->
                val kind = when {
                    e.gatewayDown -> "含手机↔路由器无线断"
                    e.internetDown -> "外网 ping 断"
                    e.tcpDown -> "仅 IPv4 网页连接断（ping 正常）"
                    else -> "外网断"
                }
                sb.append("  断流 ${e.at}，持续 ${e.durationSec} 秒（$kind）\n")
            }
            if (m.roams.isNotEmpty()) {
                sb.append("  接入点切换：${m.roams.size} 次（" + m.roams.joinToString("；") { "${it.at} ${it.from} → ${it.to}" } + "）\n")
            }
        }
        sb.append("\n以上探测都在本机完成，只做连通性测试，不会上传任何数据。")
        return sb.toString()
    }
}
