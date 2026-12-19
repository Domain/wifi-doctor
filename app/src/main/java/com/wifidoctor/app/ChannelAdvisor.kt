package com.wifidoctor.app

import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 信道环境分析（纯 Kotlin，无 Android 依赖，便于逻辑测试）：
 *
 * 根据周边 AP 扫描结果，算出当前信道上有哪些干扰源（同信道 / 重叠信道、占用了当前带宽的百分比），
 * 并给 2.4G（1/6/11，20MHz）和 5G（各 80MHz 频段）按「信号强度 × 重叠比例」打分，推荐最干净的信道。
 */
object ChannelAdvisor {

    /** 计入「较强干扰源」的最低信号 */
    private const val MIN_RSSI = -78
    /** 参与打分的更低门槛（很弱的邻居只给很小权重） */
    private const val SCORE_MIN_RSSI = -82
    /** DFS 信道的惩罚分：同样干净时优先非 DFS；只有非 DFS 明显更挤时才推荐 DFS */
    private const val DFS_PENALTY = 2.5

    private val BLOCKS_80 = listOf(
        intArrayOf(36, 48) to "36–48",
        intArrayOf(52, 64) to "52–64",
        intArrayOf(100, 112) to "100–112",
        intArrayOf(116, 128) to "116–128",
        intArrayOf(132, 144) to "132–144",
        intArrayOf(149, 161) to "149–161"
    )

    data class Interferer(
        val name: String,
        val bssid: String,
        val rssi: Int,
        val channel: Int,
        val widthMhz: Int,
        val standard: String,
        /** 同信道 / 重叠信道 */
        val kind: String,
        /** 占用了当前带宽的百分比 */
        val overlapPct: Int
    )

    /** 同一网络的其它节点（同 SSID、不同 BSSID，如 mesh 次节点）：属自家网络，不算周边干扰 */
    data class MeshPeer(
        val bssid: String,
        val rssi: Int,
        val channel: Int,
        val widthMhz: Int,
        val standard: String
    )

    data class BandPlan(
        val band: String,
        val channel: Int,
        /** 当前频宽（MHz）；按协商速率推测时也是推测值 */
        val widthMhz: Int,
        /** 频宽是否来自扫描结果（false 表示按协商速率推测） */
        val widthKnown: Boolean,
        val widthLabel: String,
        /** 当前网络加密方式，如「WPA2」「WPA3/WPA2」「开放（无加密）」，拿不到为空 */
        val security: String,
        /** ok / weak / open / unknown */
        val securityKind: String,
        /** 同频段扫到的其它 Wi-Fi 数量（不含自己） */
        val totalSameBand: Int,
        val sameCount: Int,
        val overlapCount: Int,
        /** 最强干扰源信号，0 表示没有 */
        val strongestRssi: Int,
        val interferers: List<Interferer>,
        val currentScore: Double,
        /** 推荐的 2.4G 信道（1/6/11）或 5G 80MHz 起始信道 */
        val recommendChannel: Int,
        val recommendWidthMhz: Int,
        /** 推荐的信道描述，如「6」「149–161」 */
        val recommendSpan: String,
        val recommendDfs: Boolean,
        val recommendScore: Double,
        val recommendNote: String,
        /** 当前信道/频宽是否已经就是推荐配置 */
        val currentOk: Boolean,
        /** 同一台路由器的其它 SSID 名称（共享信道，不计入干扰源与评分） */
        val sameApSsids: List<String> = emptyList(),
        /** 同一网络的其它节点（同 SSID 不同 BSSID，如 mesh 次节点；属自家网络，不计入干扰） */
        val meshPeers: List<MeshPeer> = emptyList()
    )

    private data class Candidate(
        val channel: Int,
        val width: Int,
        val span: String,
        val dfs: Boolean,
        val rawScore: Double,
        val sortScore: Double
    )

    fun isDfs5g(channel: Int): Boolean = channel in 52..64 || channel in 100..144

    private fun normMac(bssid: String): String = bssid.filter { it.isLetterOrDigit() }.uppercase(Locale.US)

    /**
     * 两个 BSSID 是否属于同一台路由器的不同虚拟 AP：
     * 1) 共用前 5 字节、只有最后一个字节不同（如 A4:BA:70:51:E0:A3 与 …:A4，Deer_5G / Deer_IoT_5G 常见做法）；
     * 2) 路由器派生 IoT / 访客 / 隐藏回程等虚拟 BSSID 时，可能改写第一个字节（如 A4→A6 的本地管理位）
     *    甚至中间字节，但 OUI 后两字节与设备尾号（MAC 后两字节）保持不变，
     *    例如 A6:BA:70:51:E0:A3、A2:BA:70:51:E0:A3 与 A4:BA:70:51:E0:A3 是同一台设备。
     * 它们共用同一套射频和信道，属于自己，不是周边干扰。
     */
    fun samePhysicalAp(a: String, b: String): Boolean {
        val x = normMac(a)
        val y = normMac(b)
        if (x.length != 12 || y.length != 12) return false
        if (x == y) return true
        if (x.substring(0, 10) == y.substring(0, 10)) return true
        // 规则 2：后 5 个字节完全一致，仅首字节的最低 3 位（本地管理位/虚拟编号）不同
        if (x.substring(2) != y.substring(2)) return false
        val diff = x.substring(0, 2).toInt(16) xor y.substring(0, 2).toInt(16)
        return (diff and 0xF8) == 0
    }

    /** 常见频段后缀；去掉后得到 SSID 的主名（例如 Deer_5G → Deer） */
    private val BAND_SUFFIXES = listOf(
        "_5ghz", "-5ghz", "_2.4ghz", "-2.4ghz", "_24ghz", "-24ghz",
        "_5g", "-5g", "_2.4g", "-2.4g", "_24g", "-24g", "_2g", "-2g",
        " 5g", " 2.4g", "_wifi", "-wifi"
    )

    fun ssidBase(ssid: String): String {
        val s = ssid.trim()
        val low = s.lowercase(Locale.US)
        for (suf in BAND_SUFFIXES) {
            if (low.endsWith(suf) && s.length - suf.length >= 2) return s.substring(0, s.length - suf.length)
        }
        return s
    }

    /**
     * 两个 SSID 是否属于同一套自家命名（<主名>、<主名>_5G、<主名>_IoT_5G、<主名>_Guest 等）。
     * 小米等路由器给 IoT / 访客网络起名时就在主 SSID 主名后加后缀，但这些虚拟 SSID 的
     * 虚拟 BSSID 不一定和主 SSID 共用 MAC 前缀，只看 BSSID 前缀会漏判，这里按 SSID 主名兜底。
     */
    fun sameSsidFamily(connSsid: String, otherSsid: String): Boolean {
        val a = connSsid.trim()
        val b = otherSsid.trim()
        if (a.isEmpty() || b.isEmpty()) return false
        if (a.equals(b, ignoreCase = true)) return true
        val base = ssidBase(a)
        if (base.length < 2) return false
        val lb = b.lowercase(Locale.US)
        val lbase = base.lowercase(Locale.US)
        if (lb == lbase) return true
        if (!lb.startsWith(lbase)) return false
        val next = lb[lbase.length]
        return next == '_' || next == '-' || next == '.' || next == ' ' || next == '(' || next == '@'
    }

    /**
     * 自家网络的已知 BSSID 集合（规范化 MAC）：
     * 1) 当前连接的 AP；
     * 2) 与当前 SSID 同名、但 BSSID 不同的其它节点（mesh 次节点，如次卧 AX3000T 的 Deer_5G）；
     * 3) 与当前 SSID 同属一个命名家族（如 Deer_IoT_5G）的 AP，即使虚拟 BSSID 不共用前缀；
     * 4) 与以上任一 BSSID 属于同一物理设备的虚拟 BSSID（如隐藏回程 SSID、IoT 虚拟 AP）。
     */
    fun ownBssids(conn: ConnInfo?, aps: List<ApInfo>): Set<String> {
        val out = HashSet<String>()
        if (conn == null) return out
        val seed = normMac(conn.bssid)
        if (seed.length == 12) out.add(seed)
        if (conn.ssid.isNotBlank()) {
            aps.forEach { ap ->
                val n = normMac(ap.bssid)
                if (n.length != 12) return@forEach
                val sameName = ap.ssid == conn.ssid
                val family = ap.band == conn.band && sameSsidFamily(conn.ssid, ap.ssid)
                if (sameName || family) out.add(n)
            }
        }
        // 同一物理设备的其它虚拟 BSSID（含隐藏 SSID）一并纳入
        val known = out.toList()
        val extra = aps.map { normMac(it.bssid) }
            .filter { n -> n.length == 12 && known.any { k -> samePhysicalAp(n, k) } }
        out.addAll(extra)
        return out
    }

    /** 扫描到的 AP 是否属于自家网络：自家 SSID 家族，或与任一自家 BSSID 属于同一物理设备 */
    fun isOwnAp(ap: ApInfo, conn: ConnInfo, ownBssids: Set<String>): Boolean {
        if (ap.band == conn.band && sameSsidFamily(conn.ssid, ap.ssid)) return true
        val n = normMac(ap.bssid)
        if (n.length != 12) return false
        return ownBssids.any { k -> samePhysicalAp(n, k) }
    }

    private fun freqOf(band: String, ch: Int): Int =
        if (band == "2.4G") (if (ch == 14) 2484 else 2407 + 5 * ch) else 5000 + 5 * ch

    private fun infer5gWidth(linkSpeed: Int): Int = when {
        linkSpeed >= 1500 -> 160
        linkSpeed >= 600 -> 80
        linkSpeed >= 300 -> 40
        else -> 20
    }

    /** 由 5G 主信道推算它所在的 80/160MHz 频段起始信道 */
    private fun align5gStart(ch: Int, width: Int): Int = when (width) {
        160 -> if (ch <= 64) 36 else 100
        80 -> BLOCKS_80.firstOrNull { ch in it.first[0]..it.first[1] }?.first?.get(0) ?: ch
        40 -> if (ch >= 149) (if (ch <= 153) 149 else 157) else 36 + ((ch - 36) / 8) * 8
        else -> ch
    }

    /** 一段连续频宽（给定起始信道与频宽）占用的频率范围 [startMHz, endMHz] */
    private fun spanForBlock(band: String, startCh: Int, widthMhz: Int): IntArray {
        // 20MHz 信道中心 = 起始信道频率；40/80/160MHz 的频段中心在起始信道中心基础上偏移 width/2 - 10
        val center = freqOf(band, startCh) + widthMhz / 2 - 10
        return intArrayOf(center - widthMhz / 2, center + widthMhz / 2)
    }

    private fun apSpan(band: String, ap: ApInfo): IntArray {
        val w = if (ap.widthMhz > 0) ap.widthMhz else 20
        val center = if (ap.centerFreq > 0) ap.centerFreq else freqOf(band, ap.channel)
        return intArrayOf(center - w / 2, center + w / 2)
    }

    private fun mySpan(band: String, ch: Int, width: Int, ap: ApInfo?): IntArray {
        if (ap != null && ap.widthMhz > 0 && ap.centerFreq > 0) {
            return intArrayOf(ap.centerFreq - ap.widthMhz / 2, ap.centerFreq + ap.widthMhz / 2)
        }
        if (band == "5G") {
            val w = when {
                width >= 160 -> 160
                width >= 80 -> 80
                width >= 40 -> 40
                else -> 20
            }
            return spanForBlock(band, align5gStart(ch, w), w)
        }
        if (width >= 40) {
            val center = freqOf(band, ch) + if (ch <= 7) 10 else -10
            return intArrayOf(center - 20, center + 20)
        }
        val f = freqOf(band, ch)
        return intArrayOf(f - 10, f + 10)
    }

    private fun overlapMhz(a: IntArray, b: IntArray): Int =
        max(0, min(a[1], b[1]) - max(a[0], b[0]))

    private fun weightOf(rssi: Int): Double = when {
        rssi >= -50 -> 4.0
        rssi >= -60 -> 3.0
        rssi >= -70 -> 1.8
        rssi >= -78 -> 1.0
        else -> 0.3
    }

    /** 某段候选频宽受到的加权干扰分：越强、重叠比例越大的邻居分越高（foreignAps 已排除自家网络） */
    private fun scoreSpan(
        band: String,
        span: IntArray,
        candWidth: Int,
        foreignAps: List<ApInfo>
    ): Double {
        var sum = 0.0
        for (ap in foreignAps) {
            if (ap.band != band || ap.bssid.isEmpty()) continue
            if (ap.rssi < SCORE_MIN_RSSI) continue
            val ov = overlapMhz(span, apSpan(band, ap))
            if (ov <= 0) continue
            val frac = min(1.0, ov.toDouble() / max(1, candWidth))
            sum += weightOf(ap.rssi) * frac
        }
        return round1(sum)
    }

    private fun round1(v: Double): Double = (v * 10).roundToInt() / 10.0

    private fun fmt(v: Double): String =
        if (v == v.toInt().toDouble()) v.toInt().toString() else String.format(Locale.US, "%.1f", v)

    /** 由扫描结果里的 capabilities 判断加密方式；返回 (显示名称, ok/weak/open/unknown) */
    fun securityOf(caps: String): Pair<String, String> {
        if (caps.isBlank()) return "" to "unknown"
        val up = caps.uppercase(Locale.US)
        val hasWpa = up.contains("WPA") || up.contains("RSN") || up.contains("SAE") || up.contains("WAPI")
        val hasWep = up.contains("WEP")
        return when {
            hasWep && !up.contains("WPA") && !up.contains("RSN") -> "WEP（已过时）" to "weak"
            !hasWpa && !hasWep -> "开放（无加密）" to "open"
            up.contains("TKIP") && !up.contains("CCMP") -> "WPA（TKIP，已过时）" to "weak"
            up.contains("SAE") -> "WPA3/WPA2" to "ok"
            up.contains("RSN") -> if (up.contains("TKIP")) "WPA2（含 TKIP）" to "weak" else "WPA2" to "ok"
            else -> "WPA（较旧）" to "weak"
        }
    }

    fun analyze(conn: ConnInfo?, aps: List<ApInfo>): BandPlan? {
        if (conn == null || conn.channel <= 0) return null
        val band = conn.band
        if (band != "2.4G" && band != "5G") return null

        val myAp = aps.firstOrNull { it.bssid.isNotEmpty() && it.bssid.equals(conn.bssid, ignoreCase = true) }
        val widthKnown = myAp != null && myAp.widthMhz > 0
        val width = when {
            widthKnown -> myAp!!.widthMhz
            band == "2.4G" -> if (conn.linkSpeed >= 200) 40 else 20
            else -> infer5gWidth(conn.linkSpeed)
        }
        val widthLabel = if (widthKnown) "${width}MHz" else "约 ${width}MHz（推测）"
        val span = mySpan(band, conn.channel, width, myAp)

        // 自家网络识别：
        // 1) 同一台路由器的其它 SSID（如 Deer_5G 旁边的 Deer_IoT_5G）：共用同一射频与信道；
        // 2) 同一网络的 mesh 节点（与当前 SSID 同名、BSSID 不同，如次卧 AX3000T 广播的 Deer_5G）及其它 SSID；
        // 3) 与当前 SSID 同属一个命名家族的虚拟 SSID（如 Deer_IoT_5G、Deer_Guest），它们的虚拟 BSSID
        //    有时并不共用 MAC 前缀，所以不能只看 BSSID；
        // 4) 与自家 BSSID 属于同一物理设备的虚拟 BSSID（如隐藏回程 SSID）。
        // 这些都属于自家，不算周边干扰，也不参与干扰评分与推荐信道打分。
        val ownMacs = ownBssids(conn, aps)
        val foreignAps = aps.filter { !isOwnAp(it, conn, ownMacs) }
        val ownOtherSsids = aps
            .filter {
                it.band == band && it.bssid.isNotEmpty() &&
                    !it.bssid.equals(conn.bssid, ignoreCase = true) &&
                    it.ssid != conn.ssid &&
                    isOwnAp(it, conn, ownMacs)
            }
            .map { it.ssid.ifBlank { "隐藏网络" } }
            .distinct()
        val meshPeers = if (conn.ssid.isNotBlank()) {
            aps.filter {
                it.band == band && it.bssid.isNotEmpty() && it.ssid == conn.ssid &&
                    !it.bssid.equals(conn.bssid, ignoreCase = true) && it.rssi >= MIN_RSSI
            }.map {
                MeshPeer(
                    bssid = it.bssid, rssi = it.rssi, channel = it.channel,
                    widthMhz = if (it.widthMhz > 0) it.widthMhz else 20, standard = it.standard
                )
            }.sortedByDescending { it.rssi }
        } else emptyList()
        val neighbors = foreignAps.filter {
            it.band == band && it.bssid.isNotEmpty() && it.rssi >= MIN_RSSI
        }
        val interferers = neighbors.mapNotNull { ap ->
            val ov = overlapMhz(span, apSpan(band, ap))
            if (ov <= 0) return@mapNotNull null
            val kind = if (ap.channel == conn.channel) "同信道" else "重叠信道"
            val pct = ((ov * 100.0 / max(1, width)).roundToInt()).coerceIn(1, 100)
            Interferer(
                name = ap.ssid.ifBlank { "隐藏网络" },
                bssid = ap.bssid,
                rssi = ap.rssi,
                channel = ap.channel,
                widthMhz = if (ap.widthMhz > 0) ap.widthMhz else 20,
                standard = ap.standard,
                kind = kind,
                overlapPct = pct
            )
        }.sortedWith(compareByDescending<Interferer> { it.rssi }.thenByDescending { it.overlapPct })

        val sameCount = interferers.count { it.kind == "同信道" }
        val overlapCount = interferers.size - sameCount
        val strongest = interferers.maxOfOrNull { it.rssi } ?: 0
        val security = securityOf(myAp?.capabilities ?: "")
        val currentScore = scoreSpan(band, span, max(1, width), foreignAps)

        val cands: List<Candidate> = if (band == "2.4G") {
            listOf(1, 6, 11).map { ch ->
                val s = scoreSpan(band, spanForBlock(band, ch, 20), 20, foreignAps)
                Candidate(ch, 20, ch.toString(), false, s, s)
            }
        } else {
            BLOCKS_80.map { pair ->
                val start = pair.first[0]
                val label = pair.second
                val s = scoreSpan(band, spanForBlock(band, start, 80), 80, foreignAps)
                val dfs = isDfs5g(start)
                Candidate(start, 80, label, dfs, s, round1(s + if (dfs) DFS_PENALTY else 0.0))
            }
        }
        val minSort = cands.minOfOrNull { it.sortScore } ?: 0.0
        val currentCand = cands.firstOrNull { c ->
            if (band == "2.4G") conn.channel == c.channel
            else {
                val r = BLOCKS_80.firstOrNull { it.second == c.span }?.first
                r != null && conn.channel in r[0]..r[1]
            }
        }
        val chosen = if (currentCand != null && currentCand.sortScore <= minSort + 0.05) {
            currentCand
        } else {
            cands.first { it.sortScore <= minSort + 0.05 }
        }
        val currentOk = currentCand != null && chosen.channel == currentCand.channel &&
            (if (band == "2.4G") width <= 20 else width <= 80)

        val curText = if (band == "2.4G") "信道 ${conn.channel}" else "信道 ${conn.channel}（${widthLabel}）"
        val recTitle = if (band == "2.4G") {
            "2.4G 建议信道 ${chosen.channel}（20MHz，干扰分 ${fmt(chosen.rawScore)}）"
        } else {
            "5G 建议 80MHz + 信道 ${chosen.span}（干扰分 ${fmt(chosen.rawScore)}，${if (chosen.dfs) "属 DFS 雷达信道" else "非 DFS"}）"
        }
        val ownNote = buildString {
            if (ownOtherSsids.isNotEmpty()) {
                append("同一路由器的其它 SSID（${ownOtherSsids.joinToString("、")}）共享该信道，不算干扰；")
            }
            if (meshPeers.isNotEmpty()) {
                append("同一网络还有节点（${meshPeers.joinToString("、") { "BSSID …${it.bssid.takeLast(8)} ${it.rssi}dBm" }}）在 ${band} 上，属自家 mesh，不算外部干扰；")
            }
        }
        val note: String = if (neighbors.isEmpty()) {
            "$recTitle；${ownNote}周边暂时没扫到其它 ${band} Wi-Fi，保持当前设置即可。"
        } else {
            "$recTitle；当前${curText} 干扰分 ${fmt(currentScore)}。" + when {
                currentOk -> "当前配置已在推荐值上。"
                band == "2.4G" -> "当前信道不如推荐信道干净，建议把 2.4G 固定为信道 ${chosen.channel}、20MHz。"
                width > 80 -> "当前频宽 ${width}MHz 偏宽，建议设为 80MHz。"
                else -> "建议按推荐值调整 5G 信道 / 频宽。"
            }
        }

        return BandPlan(
            band = band,
            channel = conn.channel,
            widthMhz = width,
            widthKnown = widthKnown,
            widthLabel = widthLabel,
            security = security.first,
            securityKind = security.second,
            totalSameBand = neighbors.size,
            sameCount = sameCount,
            overlapCount = overlapCount,
            strongestRssi = strongest,
            interferers = interferers,
            currentScore = currentScore,
            recommendChannel = chosen.channel,
            recommendWidthMhz = chosen.width,
            recommendSpan = chosen.span,
            recommendDfs = chosen.dfs,
            recommendScore = chosen.rawScore,
            recommendNote = note,
            currentOk = currentOk,
            sameApSsids = ownOtherSsids,
            meshPeers = meshPeers
        )
    }
}
