package com.wifidoctor.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

private data class Tone(val soft: Int, val solid: Int, val ink: Int, val icon: Int, val tag: String)

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var rootScroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var heroCard: LinearLayout
    private lateinit var ctaBtn: LinearLayout
    private lateinit var monitorEntry: LinearLayout
    private lateinit var lastCard: LinearLayout
    private lateinit var scanCard: LinearLayout
    private lateinit var reportContainer: LinearLayout
    private lateinit var updateBanner: LinearLayout
    private lateinit var updateEntry: LinearLayout

    private var heroKey = ""
    private val busy = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private var monitoring = false
    private var lastReport: Diagnosis.Report? = null

    // 自动更新
    private var tvUpdateSub: TextView? = null
    private var tvBannerTitle: TextView? = null
    private var pendingUpdate: Updater.UpdateInfo? = null
    private var pendingInstallApk: File? = null
    private val updateChecking = AtomicBoolean(false)
    private val updateDownloading = AtomicBoolean(false)
    @Volatile
    private var activeDownloadCancel: AtomicBoolean? = null
    private var updateDialog: AlertDialog? = null
    private val autoUpdateTask = Runnable { autoCheckUpdate() }

    // 诊断中 / 监测中的动态控件
    private var ringProgress: RingProgressView? = null
    private var tvScanSub: TextView? = null
    private val stepBadges = ArrayList<FrameLayout>()
    private val stepIcons = ArrayList<ImageView>()
    private val stepLabels = ArrayList<TextView>()
    private var tvTimer: TextView? = null
    private var tvMonRounds: TextView? = null
    private var tvMonEvents: TextView? = null
    private var tvMonRate: TextView? = null
    private var tvMonSub: TextView? = null
    private var btnStopMonitor: TextView? = null

    private val statusTask = object : Runnable {
        override fun run() {
            if (!busy.get()) refreshStatus()
            handler.postDelayed(this, 2000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        ensurePermissions()
        refreshStatus()
        handler.post(statusTask)
        lastReport = loadSavedReport()
        lastReport?.let { showLastCard(it) }
        // 启动后静默检查一次更新（成功且是新版时才在首页显示提示）
        handler.postDelayed(autoUpdateTask, 1500L)
    }

    override fun onResume() {
        super.onResume()
        // 从「允许安装未知应用」设置页返回后继续安装
        val apk = pendingInstallApk ?: return
        if (!apk.exists()) {
            pendingInstallApk = null
            return
        }
        if (Updater.canInstall(this)) {
            pendingInstallApk = null
            handler.postDelayed({
                if (!isFinishing && !isDestroyed) Updater.install(this, apk)
            }, 300L)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(statusTask)
        handler.removeCallbacks(autoUpdateTask)
        activeDownloadCancel?.set(true)
        updateDialog?.dismiss()
        cancelFlag.set(true)
        super.onDestroy()
    }

    // ---------- 基础工具 ----------

    private fun lp(
        w: Int = MATCH_PARENT,
        h: Int = WRAP_CONTENT,
        left: Int = 0,
        top: Int = 0,
        right: Int = 0,
        bottom: Int = 0,
        weight: Float = 0f
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h).apply {
        setMargins(dp(left), dp(top), dp(right), dp(bottom))
        this.weight = weight
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /** 当前接入点的显示名：用户标过就用标记名，否则显示 BSSID 后 8 位 */
    private fun apDisplayName(bssid: String): String {
        val label = MeshStore.labelOf(this, bssid)
        if (label.isNotEmpty()) return label
        val tail = bssid.uppercase().takeLast(8)
        return if (tail.isNotEmpty()) "未命名接入点 $tail" else "未知接入点"
    }

    private fun applyNodeLabel(bssid: String, name: String) {
        MeshStore.setLabel(this, bssid, name)
        heroKey = ""
        refreshStatus()
        if (name.isBlank()) toast("已清除这个接入点的标记") else toast("已标记为「${name.trim()}」，下次连到它就会直接显示")
    }

    /** 给当前接入点命名：系统 API 拿不到 mesh 节点名，只能靠 BSSID + 用户标记，这里负责引导和保存 */
    private fun showNodeDialog(c: ConnInfo) {
        val current = MeshStore.labelOf(this, c.bssid)
        val options = ArrayList<String>()
        val defaults = listOf("主路由 BE6500Pro", "次卧 AX3000T")
        options.addAll(defaults)
        for (n in MeshStore.knownNames(this)) {
            if (!options.contains(n)) options.add(n)
        }
        val customIndex = options.size
        options.add("自定义名称…")
        val clearIndex = if (current.isNotEmpty()) {
            options.add("清除标记（当前：$current）")
            options.size - 1
        } else -1

        val standardHint = when (c.standard) {
            "Wi-Fi 7" -> "当前协商为 Wi-Fi 7：家里只有主路由 BE6500Pro 支持 Wi-Fi 7，大概率连的是它（仍以实际为准）。"
            "Wi-Fi 6" -> "当前协商为 Wi-Fi 6：BE6500Pro 和 AX3000T 都支持，单看这一项分不出是哪个节点。"
            else -> ""
        }
        val msg = buildString {
            append("接入点 BSSID：${c.bssid.uppercase()}\n")
            append("信号 ${c.rssi}dBm · ${c.band} · 信道 ${c.channel}")
            if (c.standard.isNotEmpty()) append(" · ${c.standard}")
            append("\n\n")
            if (standardHint.isNotEmpty()) append(standardHint).append("\n\n")
            append("小技巧：走到某个节点旁边 1–2 米再看这里，哪个信号强就是它。同一个节点的 2.4G 和 5G 是不同的接入点（BSSID 不同），各标记一次后 App 就会一直认得。")
        }

        AlertDialog.Builder(this)
            .setTitle("当前连的是哪个 mesh 节点？")
            .setMessage(msg)
            .setPositiveButton("选择节点") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("把 ${c.bssid.uppercase()} 标记为")
                    .setItems(options.toTypedArray()) { _, which ->
                        when {
                            which < defaults.size || which < customIndex -> applyNodeLabel(c.bssid, options[which])
                            which == customIndex -> showCustomNodeDialog(c.bssid, current)
                            which == clearIndex -> applyNodeLabel(c.bssid, "")
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showCustomNodeDialog(bssid: String, current: String) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            hint = "例如：主卧门口的路由器"
            setText(current)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("自定义节点名称")
            .setView(input)
            .setPositiveButton("保存") { _, _ -> applyNodeLabel(bssid, input.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun whiteCard(radiusDp: Float = 22f, padH: Int = 16, padV: Int = 15): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, radiusDp, Palette.LINE, 1f)
            setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
            elevation = dp(1f)
        }

    // ---------- 界面骨架 ----------

    private fun buildUi(): View {
        rootScroll = ScrollView(this).apply {
            setBackgroundColor(Palette.BG)
            isFillViewport = true
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(26))
        }
        rootScroll.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        content.addView(buildTopBar(), lp())
        content.addView(
            tv("站在出问题的地方，点一下，30 秒查清哪一层有问题。", 12.5f, Palette.INK2)
                .apply { setPadding(0, dp(7), 0, dp(2)) },
            lp()
        )

        heroCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(heroCard, lp(top = 8))

        updateBanner = buildUpdateBanner()
        content.addView(updateBanner, lp(top = 10))

        ctaBtn = buildCta()
        content.addView(ctaBtn, lp(h = dp(68), top = 14))

        monitorEntry = buildMonitorEntry()
        content.addView(monitorEntry, lp(top = 10))

        lastCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        content.addView(lastCard, lp(top = 10))

        scanCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        content.addView(scanCard, lp(top = 14))

        reportContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(reportContainer, lp(top = 16))

        updateEntry = buildUpdateEntry()
        content.addView(updateEntry, lp(top = 18))

        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val shield = ImageView(this).apply {
            setImageResource(R.drawable.ic_shield)
            setColorFilter(Palette.INK3)
        }
        foot.addView(shield, LinearLayout.LayoutParams(dp(13), dp(13)))
        foot.addView(tv(" 全部检测在本机完成 · 不上传数据", 11f, Palette.INK3))
        content.addView(foot, lp(top = 22))
        return rootScroll
    }

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = ImageView(this).apply { setImageResource(R.drawable.ic_brand_mark) }
        bar.addView(brand, LinearLayout.LayoutParams(dp(36), dp(36)))
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        col.addView(tv("WiFi 医生", 17.5f, Palette.INK, bold = true))
        col.addView(
            tv("网络体检 · 本机完成", 10.5f, Palette.INK3)
                .apply { setPadding(0, dp(3), 0, 0) }
        )
        bar.addView(col, lp(0, WRAP_CONTENT, weight = 1f))

        val help = TextView(this).apply {
            text = "?"
            textSize = 16f
            setTextColor(Palette.PRIMARY)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = pressable(rounded(Palette.PRIMARY_SOFT, 18f), 18f, blend(Palette.PRIMARY, 0.16f))
            contentDescription = "使用说明"
            setOnClickListener { showHelp() }
        }
        bar.addView(help, LinearLayout.LayoutParams(dp(36), dp(36)))
        return bar
    }

    private fun buildCta(): LinearLayout {
        val cta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(16), 0)
            background = pressable(rounded(Palette.PRIMARY, 20f), 20f, white(0.22f))
            elevation = dp(4f)
            isClickable = true
            contentDescription = "开始诊断"
            setOnClickListener { startQuickDiagnosis() }
        }
        cta.addView(iconBadge(R.drawable.ic_pulse, 40, white(0.12f), Color.WHITE, 21))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv("开始诊断", 17f, Color.WHITE, bold = true))
        col.addView(
            tv("站着别动，约 30 秒查 4 层网络", 11.5f, white(0.78f))
                .apply { setPadding(0, dp(3), 0, 0) }
        )
        cta.addView(col, lp(0, WRAP_CONTENT, left = 12, weight = 1f))
        val arrow = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_right)
            setColorFilter(white(0.9f))
        }
        cta.addView(arrow, LinearLayout.LayoutParams(dp(20), dp(20)))
        return cta
    }

    private fun buildMonitorEntry(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(12), dp(13))
            background = pressable(rounded(Color.WHITE, 18f, Palette.LINE, 1f), 18f, blend(Palette.PRIMARY, 0.08f))
            elevation = dp(1f)
            isClickable = true
            contentDescription = "连续监测 3 分钟"
            setOnClickListener { onMonitorClick() }
        }
        card.addView(iconBadge(R.drawable.ic_clock, 38, Palette.PRIMARY_SOFT, Palette.PRIMARY, 19))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv("连续监测 3 分钟", 14.5f, Palette.INK, bold = true))
        col.addView(
            tv("问题偶尔出现时用，抓住间歇断网", 11.5f, Palette.INK2)
                .apply { setPadding(0, dp(3), 0, 0) }
        )
        card.addView(col, lp(0, WRAP_CONTENT, left = 12, weight = 1f))
        val chev = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(Palette.INK3)
        }
        card.addView(chev, LinearLayout.LayoutParams(dp(17), dp(17)))
        return card
    }

    // ---------- 当前连接卡 ----------

    private fun refreshStatus() {
        val c = WifiProbe.current(this)
        val n = WifiProbe.netConfig(this)
        val key = if (c == null) {
            "none|${n?.ip}|${n?.gateway}"
        } else {
            "${c.ssid}|${c.bssid}|${c.band}|${c.channel}|${c.rssi}|${c.linkSpeed}|${c.standard}|" +
                "${MeshStore.labelOf(this, c.bssid)}|" +
                "${n?.ip}|${n?.gateway}|${n?.dns?.joinToString(",")}|${n?.validated}"
        }
        if (key == heroKey) return
        heroKey = key
        if (c == null) renderHeroDisconnected() else renderHeroConnected(c, n)
    }

    private fun heroFoot(label: String, value: String): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv(label, 10f, white(0.62f)))
        col.addView(
            tv(value, 12.5f, white(0.95f), medium = true)
                .apply { setPadding(0, dp(3), 0, 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        )
        return col
    }

    private fun renderHeroConnected(c: ConnInfo, n: NetConfig?) {
        heroCard.removeAllViews()
        heroCard.background = gradient(intArrayOf(Palette.PRIMARY_DARK, 0xFF15805F.toInt()), 24f)
        heroCard.elevation = dp(5f)
        heroCard.setPadding(dp(18), dp(16), dp(18), dp(14))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dot = View(this).apply { background = rounded(0xFF7FE7BD.toInt(), 4f) }
        top.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)))
        top.addView(tv("当前连接", 12f, white(0.82f)).apply { setPadding(dp(7), 0, 0, 0) })
        top.addView(View(this), lp(0, dp(1), weight = 1f))
        val apsForEnv = try { WifiProbe.scan(this) } catch (_: Exception) { emptyList() }
        val envNow = ChannelAdvisor.analyze(c, apsForEnv)
        val envCount = envNow?.interferers?.size ?: 0
        val chipText = "${c.band} · 信道 ${c.channel}" + if (envCount > 0) " · 干扰 $envCount" else ""
        val chip = tv(chipText, 11f, white(0.92f), medium = true).apply {
            background = rounded(white(0.14f), 11f)
            setPadding(dp(9), dp(5), dp(9), dp(5))
        }
        top.addView(chip)
        heroCard.addView(top, lp())

        val mid = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(
            tv(c.ssid.ifEmpty { "(隐藏网络)" }, 23f, Color.WHITE, bold = true).apply {
                setPadding(0, dp(11), dp(8), 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        info.addView(
            tv(
                "协商速率 ${c.linkSpeed} Mbps" + if (c.standard.isNotEmpty()) " · ${c.standard}" else "",
                12f, white(0.78f)
            ).apply { setPadding(0, dp(5), 0, 0) }
        )
        val validated = n?.validated == true
        // 有 IPv6 但没拿到 IPv4（DHCPv4 未完成）：系统可能仍显示已连接，这里单独提示
        val ipv6Only = n != null && (n.ip.isEmpty() || n.ip.startsWith("169.254.")) && n.ipv6.isNotEmpty()
        val okText = when {
            ipv6Only -> "只有 IPv6，未拿到 IPv4 地址"
            validated -> "系统判定可上网"
            else -> "系统判定可能无法上网"
        }
        val okGood = validated && !ipv6Only
        val okPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(white(0.14f), 11f)
            setPadding(dp(8), dp(5), dp(10), dp(5))
        }
        val okIcon = ImageView(this).apply {
            setImageResource(if (okGood) R.drawable.ic_check else R.drawable.ic_alert)
            setColorFilter(if (okGood) Palette.MINT else 0xFFFFD58A.toInt())
        }
        okPill.addView(okIcon, LinearLayout.LayoutParams(dp(11), dp(11)))
        okPill.addView(
            tv(
                okText,
                10.5f,
                if (okGood) white(0.92f) else 0xFFFFE2B0.toInt(),
                medium = true
            ).apply { setPadding(dp(5), 0, 0, 0) }
        )
        info.addView(okPill, lp(WRAP_CONTENT, WRAP_CONTENT, top = 10))
        mid.addView(info, lp(0, WRAP_CONTENT, weight = 1f))

        val ring = RingGaugeView(this).apply {
            configure(track = white(0.20f), progress = Palette.MINT, text = Color.WHITE, sub = white(0.72f))
            setRssi(c.rssi)
        }
        mid.addView(ring, LinearLayout.LayoutParams(dp(92), dp(92)))
        heroCard.addView(mid, lp(top = 2))

        // 当前连的 mesh 节点：系统拿不到节点名，用 BSSID + 用户标记来显示
        val nodeName = MeshStore.labelOf(this, c.bssid)
        val nodeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(8), dp(8))
            background = pressable(rounded(white(if (nodeName.isEmpty()) 0.20f else 0.13f), 13f), 13f, white(0.20f))
            isClickable = true
            contentDescription = "标记当前 mesh 节点"
            setOnClickListener { showNodeDialog(c) }
        }
        val linkIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_link)
            setColorFilter(Palette.MINT)
        }
        nodeRow.addView(linkIcon, LinearLayout.LayoutParams(dp(14), dp(14)))
        val nodeCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        nodeCol.addView(
            tv(
                if (nodeName.isNotEmpty()) "节点：$nodeName" else "节点：未命名 · 点此标记是哪个节点",
                12.5f, Color.WHITE, bold = nodeName.isNotEmpty()
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        val nodeSub = "BSSID ${c.bssid.uppercase()}" +
            (if (c.standard.isNotEmpty()) " · ${c.standard}" else "") +
            (if (nodeName.isNotEmpty()) " · 点此修改" else "")
        nodeCol.addView(
            tv(nodeSub, 9.5f, white(0.62f)).apply {
                setPadding(0, dp(3), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        nodeRow.addView(nodeCol, lp(0, WRAP_CONTENT, left = 8, right = 4, weight = 1f))
        val nodeChev = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(white(0.7f))
        }
        nodeRow.addView(nodeChev, LinearLayout.LayoutParams(dp(15), dp(15)))
        heroCard.addView(nodeRow, lp(top = 10))

        val div = View(this).apply { setBackgroundColor(white(0.14f)) }
        heroCard.addView(div, lp(h = dp(1), top = 12))

        val foot = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        foot.addView(heroFoot("网关", n?.gateway?.ifEmpty { "-" } ?: "-"), lp(0, WRAP_CONTENT, weight = 1f))
        foot.addView(heroFoot("DNS", n?.dns?.firstOrNull()?.ifEmpty { "-" } ?: "-"), lp(0, WRAP_CONTENT, weight = 1f))
        heroCard.addView(foot, lp(top = 10))
    }

    private fun renderHeroDisconnected() {
        heroCard.removeAllViews()
        heroCard.background = rounded(Color.WHITE, 24f, Palette.LINE, 1f)
        heroCard.elevation = dp(1f)
        heroCard.setPadding(dp(18), dp(16), dp(18), dp(16))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(tv("还没连上家里的 Wi-Fi", 18f, Palette.INK, bold = true))
        info.addView(
            tv("打开 WLAN 连上家里的 Wi-Fi（2.4G / 5G 都行），再回来体检。", 12.5f, Palette.INK2)
                .apply { setPadding(0, dp(6), dp(8), 0); setLineSpacing(0f, 1.35f) }
        )
        info.addView(
            tv("打开 WLAN 设置  ›", 13f, Palette.PRIMARY, bold = true).apply {
                setPadding(0, dp(10), 0, dp(2))
                setOnClickListener {
                    try {
                        startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                    } catch (_: Exception) {
                        toast("请手动打开系统 WLAN 设置")
                    }
                }
            }
        )
        row.addView(info, lp(0, WRAP_CONTENT, weight = 1f))
        val ring = RingGaugeView(this).apply {
            configure(track = 0xFFE6ECE8.toInt(), progress = 0xFFC9D6CF.toInt(), text = Palette.INK3, sub = Palette.INK3)
            setRssi(null)
        }
        row.addView(ring, LinearLayout.LayoutParams(dp(92), dp(92)))
        heroCard.addView(row)
    }

    // ---------- 上次诊断卡片 ----------

    private fun showLastCard(report: Diagnosis.Report) {
        lastCard.removeAllViews()
        lastCard.background = pressable(rounded(Color.WHITE, 18f, Palette.LINE, 1f), 18f, blend(Palette.PRIMARY, 0.06f))
        lastCard.setPadding(dp(14), dp(12), dp(12), dp(12))
        lastCard.elevation = dp(1f)

        val dot = View(this).apply { background = rounded(levelColor(report.level), 5f) }
        lastCard.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv("上次诊断 · ${shortTime(report.timeLabel)}", 11f, Palette.INK3))
        col.addView(
            tv(cleanHeadline(report.headline), 13.5f, Palette.INK, bold = true).apply {
                setPadding(0, dp(3), 0, 0)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        lastCard.addView(col, lp(0, WRAP_CONTENT, left = 10, right = 8, weight = 1f))

        val viewBtn = tv("查看", 13f, Palette.PRIMARY, bold = true).apply {
            background = pressable(rounded(Palette.PRIMARY_SOFT, 12f), 12f, blend(Palette.PRIMARY, 0.14f))
            setPadding(dp(13), dp(8), dp(13), dp(8))
            setOnClickListener {
                reportContainer.visibility = View.VISIBLE
                renderReport(report)
                lastCard.visibility = View.GONE
                rootScroll.post { rootScroll.smoothScrollTo(0, (reportContainer.top - dp(10)).coerceAtLeast(0)) }
            }
        }
        lastCard.addView(viewBtn)
        lastCard.visibility = View.VISIBLE
    }

    // ---------- 权限 ----------

    private fun ensurePermissions(): Boolean {
        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), 1001)
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (grantResults.any { it != PackageManager.PERMISSION_GRANTED }) {
                toast("需要定位权限才能读取 Wi-Fi 名称和扫描周边（Android 的规定）")
            }
            refreshStatus()
        }
    }

    // ---------- 诊断中界面 ----------

    private fun enterScan(monitor: Boolean) {
        busy.set(true)
        cancelFlag.set(false)
        monitoring = monitor
        ctaBtn.visibility = View.GONE
        monitorEntry.visibility = View.GONE
        lastCard.visibility = View.GONE
        reportContainer.visibility = View.GONE
        scanCard.visibility = View.VISIBLE
        scanCard.removeAllViews()
        scanCard.elevation = dp(3f)
        ringProgress = null
        tvScanSub = null
        stepBadges.clear()
        stepIcons.clear()
        stepLabels.clear()
        tvTimer = null
        tvMonRounds = null
        tvMonEvents = null
        tvMonRate = null
        tvMonSub = null
        btnStopMonitor = null
        if (monitor) buildMonitorLayout() else buildScanLayout()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        rootScroll.post { rootScroll.smoothScrollTo(0, (scanCard.top - dp(8)).coerceAtLeast(0)) }
    }

    private fun buildScanLayout() {
        scanCard.background = rounded(Color.WHITE, 24f, Palette.LINE, 1f)
        scanCard.setPadding(dp(18), dp(18), dp(18), dp(18))

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val ring = RingProgressView(this).apply { update(1f / 6f, "1/6") }
        ringProgress = ring
        head.addView(ring, LinearLayout.LayoutParams(dp(74), dp(74)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv("正在检查网络…", 16.5f, Palette.INK, bold = true))
        col.addView(
            tv("请保持手机不动", 11.5f, Palette.INK3)
                .apply { setPadding(0, dp(4), 0, 0) }
        )
        val sub = tv("读取当前连接…", 12.5f, Palette.PRIMARY, medium = true).apply {
            setPadding(0, dp(9), 0, 0)
            setLineSpacing(0f, 1.3f)
            maxLines = 2
        }
        tvScanSub = sub
        col.addView(sub)
        head.addView(col, lp(0, WRAP_CONTENT, left = 14, weight = 1f))
        scanCard.addView(head)

        val div = View(this).apply { setBackgroundColor(Palette.LINE) }
        scanCard.addView(div, lp(h = dp(1), top = 16))

        val steps = listOf(
            "读取当前连接",
            "测试手机 → 路由器",
            "测试路由器 → 外网",
            "对照测试网页连接",
            "检查域名解析与周边",
            "生成诊断报告"
        )
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((i, label) in steps.withIndex()) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val badge = FrameLayout(this)
            val icon = ImageView(this)
            badge.addView(icon, FrameLayout.LayoutParams(dp(11), dp(11), Gravity.CENTER))
            row.addView(badge, LinearLayout.LayoutParams(dp(18), dp(18)))
            val tvLabel = tv(label, 13f, Palette.INK3)
            row.addView(tvLabel, lp(0, WRAP_CONTENT, left = 10, weight = 1f))
            stepBadges.add(badge)
            stepIcons.add(icon)
            stepLabels.add(tvLabel)
            list.addView(row, lp(h = dp(31), top = if (i == 0) 10 else 0))
        }
        scanCard.addView(list)
        updateScanStep(0)
    }

    private fun updateScanStep(step: Int) {
        val total = stepLabels.size
        for (i in 0 until total) {
            val badge = stepBadges[i]
            val icon = stepIcons[i]
            val label = stepLabels[i]
            when {
                i < step -> {
                    badge.background = rounded(Palette.PRIMARY, 9f)
                    icon.setImageResource(R.drawable.ic_check)
                    icon.setColorFilter(Color.WHITE)
                    label.setTextColor(Palette.INK2)
                    label.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                }
                i == step -> {
                    badge.background = rounded(Palette.PRIMARY_SOFT, 9f)
                    icon.setImageResource(R.drawable.ic_pulse)
                    icon.setColorFilter(Palette.PRIMARY)
                    label.setTextColor(Palette.INK)
                    label.typeface = Typeface.create("sans-serif", Typeface.BOLD)
                }
                else -> {
                    badge.background = rounded(Color.TRANSPARENT, 9f, Palette.LINE, 1.5f)
                    icon.setImageDrawable(null)
                    label.setTextColor(Palette.INK3)
                    label.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                }
            }
        }
        ringProgress?.update((step + 0.6f) / 6f, "${(step + 1).coerceAtMost(6)}/6")
    }

    private fun buildMonitorLayout() {
        scanCard.background = rounded(Color.WHITE, 24f, Palette.LINE, 1f)
        scanCard.setPadding(dp(18), dp(16), dp(18), dp(16))

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(iconBadge(R.drawable.ic_clock, 38, Palette.PRIMARY_SOFT, Palette.PRIMARY, 19))
        val hc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hc.addView(tv("连续监测中", 15.5f, Palette.INK, bold = true))
        val sub = tv("正常用手机即可，发现断流会被记录下来", 11.5f, Palette.INK2)
            .apply { setPadding(0, dp(3), 0, 0) }
        tvMonSub = sub
        hc.addView(sub)
        head.addView(hc, lp(0, WRAP_CONTENT, left = 12, weight = 1f))
        scanCard.addView(head)

        val timerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val timer = tv("00:00", 40f, Palette.PRIMARY, bold = true).apply { fontFeatureSettings = "tnum" }
        tvTimer = timer
        timerRow.addView(timer)
        timerRow.addView(
            tv(" / 03:00", 14f, Palette.INK3, medium = true)
                .apply { setPadding(0, 0, 0, dp(7)) }
        )
        scanCard.addView(timerRow, lp(top = 14))

        val stats = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val m1 = statTile("已完成", "0 轮")
        val m2 = statTile("断流", "0 次")
        val m3 = statTile("网页连接成功", "—")
        tvMonRounds = m1.second
        tvMonEvents = m2.second
        tvMonRate = m3.second
        stats.addView(m1.first, lp(0, WRAP_CONTENT, right = 8, weight = 1f))
        stats.addView(m2.first, lp(0, WRAP_CONTENT, right = 8, weight = 1f))
        stats.addView(m3.first, lp(0, WRAP_CONTENT, weight = 1f))
        scanCard.addView(stats, lp(top = 12))

        val stop = tv("提前结束并出报告", 14f, Palette.PRIMARY, bold = true).apply {
            gravity = Gravity.CENTER
            background = pressable(
                rounded(Color.TRANSPARENT, 14f, Palette.PRIMARY, 1.5f),
                14f,
                blend(Palette.PRIMARY, 0.1f)
            )
            setOnClickListener {
                if (!cancelFlag.get()) {
                    cancelFlag.set(true)
                    tvMonSub?.text = "正在收尾并生成报告…"
                    btnStopMonitor?.alpha = 0.5f
                }
            }
        }
        btnStopMonitor = stop
        scanCard.addView(stop, lp(h = dp(46), top = 14))
    }

    private fun statTile(label: String, value: String): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = rounded(Palette.SOFT, 14f)
        }
        val v = tv(value, 16f, Palette.INK, bold = true)
        box.addView(v)
        box.addView(tv(label, 10.5f, Palette.INK3).apply { setPadding(0, dp(4), 0, 0) })
        return Pair(box, v)
    }

    private fun postStep(step: Int, msg: String) {
        handler.post {
            if (busy.get() && !monitoring) {
                tvScanSub?.text = msg
                updateScanStep(step)
            }
        }
    }

    private fun postMonitor(elapsed: Int, rounds: Int, events: Int, tcpOk: Int) {
        handler.post {
            if (monitoring) {
                tvTimer?.text = mmss(elapsed)
                tvMonRounds?.text = "$rounds 轮"
                tvMonEvents?.text = "$events 次"
                tvMonRate?.text = if (rounds > 0) "${tcpOk * 100 / rounds}%" else "—"
            }
        }
    }

    private fun finishReport(report: Diagnosis.Report) {
        handler.post {
            busy.set(false)
            monitoring = false
            cancelFlag.set(false)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            scanCard.visibility = View.GONE
            scanCard.removeAllViews()
            ringProgress = null
            tvScanSub = null
            tvTimer = null
            tvMonRounds = null
            tvMonEvents = null
            tvMonRate = null
            tvMonSub = null
            btnStopMonitor = null
            stepBadges.clear()
            stepIcons.clear()
            stepLabels.clear()
            ctaBtn.visibility = View.VISIBLE
            monitorEntry.visibility = View.VISIBLE
            lastCard.visibility = View.GONE
            reportContainer.visibility = View.VISIBLE
            lastReport = report
            saveReport(report)
            renderReport(report)
            rootScroll.post { rootScroll.smoothScrollTo(0, (reportContainer.top - dp(10)).coerceAtLeast(0)) }
        }
    }

    private fun finishError(e: Exception) {
        handler.post {
            busy.set(false)
            monitoring = false
            cancelFlag.set(false)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            scanCard.visibility = View.VISIBLE
            scanCard.removeAllViews()
            scanCard.background = rounded(Color.WHITE, 24f, Palette.LINE, 1f)
            scanCard.setPadding(dp(18), dp(16), dp(18), dp(16))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(iconBadge(R.drawable.ic_alert, 34, Palette.BAD_SOFT, Palette.BAD, 18))
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(tv("诊断没有完成", 14.5f, Palette.INK, bold = true))
            col.addView(
                tv("请稍后再试一次（${e.message ?: e.javaClass.simpleName}）", 12f, Palette.INK2)
                    .apply { setPadding(0, dp(3), 0, 0) }
            )
            row.addView(col, lp(0, WRAP_CONTENT, left = 10, weight = 1f))
            scanCard.addView(row)
            ctaBtn.visibility = View.VISIBLE
            monitorEntry.visibility = View.VISIBLE
            if (reportContainer.childCount > 0) reportContainer.visibility = View.VISIBLE
            rootScroll.post { rootScroll.smoothScrollTo(0, (scanCard.top - dp(8)).coerceAtLeast(0)) }
        }
    }

    // ---------- 单次诊断 ----------

    private fun startQuickDiagnosis() {
        if (busy.get()) return
        if (!ensurePermissions()) {
            toast("需要授予定位权限才能诊断")
            return
        }
        enterScan(false)
        Thread {
            try {
                val ctx = applicationContext
                val conn = WifiProbe.current(ctx)
                val net = WifiProbe.netConfig(ctx)
                if (conn == null) {
                    finishReport(
                        Diagnosis.analyze(
                            Diagnosis.Snapshot(
                                timeLabel = nowLabel(), conn = null, net = net,
                                gatewayPing = null, internetPing = null, dns = null,
                                aps = emptyList(), secondHop = null
                            )
                        )
                    )
                    return@Thread
                }

                postStep(1, "测试手机到路由器（约 10 秒）…")
                val gwHost = net?.gateway?.takeIf { it.isNotEmpty() }
                val gwPing = if (gwHost != null) NetProbe.ping(gwHost, 20) else null

                postStep(2, "测试路由器到外网（约 10 秒）…")
                val inetPing = NetProbe.ping(Diagnosis.PUBLIC_IP, 20)

                postStep(3, "对照测试 IPv4 网页连接 / IPv6 / UDP…")
                val tcp = NetProbe.tcpCheck(gwHost, net?.ipv6?.isNotEmpty() == true)

                postStep(4, "检查域名解析与周边 Wi-Fi…")
                val dns = NetProbe.dnsTest(listOf("www.baidu.com", "www.qq.com"))
                val dnsHijack = NetProbe.dnsHijackCheck()
                val secondHop = if (gwHost != null) NetProbe.secondHop(Diagnosis.PUBLIC_IP, gwHost) else null
                val aps = scanNeighbors()

                postStep(5, "生成诊断报告…")
                val snapshot = Diagnosis.Snapshot(
                    timeLabel = nowLabel(), conn = conn, net = net,
                    gatewayPing = gwPing, internetPing = inetPing, dns = dns,
                    aps = aps, secondHop = secondHop, tcp = tcp,
                    nodeName = MeshStore.labelOf(ctx, conn.bssid),
                    dnsHijack = dnsHijack
                )
                finishReport(Diagnosis.analyze(snapshot))
            } catch (e: Exception) {
                finishError(e)
            }
        }.start()
    }

    // ---------- 连续监测 ----------

    private fun onMonitorClick() {
        if (monitoring) {
            cancelFlag.set(true)
            tvMonSub?.text = "正在收尾并生成报告…"
            btnStopMonitor?.alpha = 0.5f
            return
        }
        startMonitor()
    }

    private fun startMonitor() {
        if (busy.get()) return
        if (!ensurePermissions()) {
            toast("需要授予定位权限才能诊断")
            return
        }
        enterScan(true)
        val totalSec = 180
        val intervalMs = 2000L

        Thread {
            try {
                val ctx = applicationContext
                val conn = WifiProbe.current(ctx)
                val net = WifiProbe.netConfig(ctx)
                if (conn == null) {
                    finishReport(
                        Diagnosis.analyze(
                            Diagnosis.Snapshot(
                                timeLabel = nowLabel(), conn = null, net = net,
                                gatewayPing = null, internetPing = null, dns = null,
                                aps = emptyList(), secondHop = null
                            )
                        )
                    )
                    return@Thread
                }

                handler.post { tvMonSub?.text = "正在检测 DNS、路由层级与周边 Wi-Fi…" }
                val dns = NetProbe.dnsTest(listOf("www.baidu.com", "www.qq.com"))
                val dnsHijack = NetProbe.dnsHijackCheck()
                val gwHost = net?.gateway?.takeIf { it.isNotEmpty() }
                val secondHop = if (gwHost != null) NetProbe.secondHop(Diagnosis.PUBLIC_IP, gwHost) else null
                val aps = scanNeighbors()

                val rounds = (totalSec * 1000 / intervalMs).toInt()
                var gwOkCount = 0
                var inetOkCount = 0
                var tcpOkCount = 0
                val gwSamples = ArrayList<Double>()
                val inetSamples = ArrayList<Double>()
                val events = ArrayList<Diagnosis.OutageEvent>()
                val startTs = System.currentTimeMillis()

                var failRun = 0
                var runStart = 0L
                var runGwDown = false
                var runInetDown = false
                var runTcpDown = false

                // 监测手机是否在 mesh 节点之间切换（BSSID 变化）
                var lastBssid = conn.bssid
                val roams = ArrayList<Diagnosis.RoamEvent>()

                var doneRounds = 0
                while (doneRounds < rounds && !cancelFlag.get() && (System.currentTimeMillis() - startTs) < totalSec * 1000L) {
                    val gwRes = if (gwHost != null) NetProbe.pingOnce(gwHost) else null
                    val inetRes = NetProbe.pingOnce(Diagnosis.PUBLIC_IP)
                    // 每轮顺带测一次外网 IPv4 TCP 443：光猫会话表满时 ping 仍通，只有新 TCP 连接超时
                    val tcpRes = NetProbe.tcpOnce("223.5.5.5", 443, 1500)

                    // 记录 mesh 节点切换（BSSID 变了）
                    try {
                        val curConn = WifiProbe.current(ctx)
                        if (curConn != null && curConn.bssid.isNotEmpty() &&
                            !curConn.bssid.equals(lastBssid, ignoreCase = true)
                        ) {
                            roams.add(
                                Diagnosis.RoamEvent(
                                    at = clockLabel(System.currentTimeMillis()),
                                    from = apDisplayName(lastBssid),
                                    to = apDisplayName(curConn.bssid)
                                )
                            )
                            lastBssid = curConn.bssid
                        }
                    } catch (_: Exception) {
                    }
                    val gwDown = gwHost != null && (gwRes == null || !gwRes.reachable)
                    val inetDown = inetRes == null || !inetRes.reachable
                    val tcpDown = !tcpRes.ok

                    if (gwHost == null) {
                        gwOkCount++
                    } else if (!gwDown) {
                        gwOkCount++
                        gwRes?.let { gwSamples.add(it.avgMs) }
                    }
                    if (!inetDown) {
                        inetOkCount++
                        inetRes?.let { inetSamples.add(it.avgMs) }
                    }
                    if (!tcpDown) tcpOkCount++

                    if (gwDown || inetDown || tcpDown) {
                        if (failRun == 0) {
                            runStart = System.currentTimeMillis()
                            runGwDown = false
                            runInetDown = false
                            runTcpDown = false
                        }
                        failRun++
                        if (gwDown) runGwDown = true
                        if (inetDown) runInetDown = true
                        if (tcpDown) runTcpDown = true
                    } else {
                        if (failRun >= 2) {
                            val dur = ((System.currentTimeMillis() - runStart) / 1000).toInt().coerceAtLeast(1)
                            events.add(
                                Diagnosis.OutageEvent(clockLabel(runStart), dur, runGwDown, runInetDown, runTcpDown)
                            )
                        }
                        failRun = 0
                        runGwDown = false
                        runInetDown = false
                        runTcpDown = false
                    }

                    doneRounds++
                    val elapsed = ((System.currentTimeMillis() - startTs) / 1000).toInt()
                    val shownEvents = events.size + if (failRun >= 2) 1 else 0
                    postMonitor(elapsed, doneRounds, shownEvents, tcpOkCount)
                    if (doneRounds < rounds && !cancelFlag.get()) Thread.sleep(intervalMs)
                }

                // 收尾：还在持续中的断流事件
                if (failRun >= 2) {
                    val dur = ((System.currentTimeMillis() - runStart) / 1000).toInt().coerceAtLeast(1)
                    events.add(
                        Diagnosis.OutageEvent(clockLabel(runStart), dur, runGwDown, runInetDown, runTcpDown)
                    )
                }

                val actualRounds = doneRounds
                val durationSec = ((System.currentTimeMillis() - startTs) / 1000).toInt()
                val gwPing = buildAggregate(gwHost ?: "", actualRounds, gwOkCount, gwSamples)
                val inetPing = buildAggregate(Diagnosis.PUBLIC_IP, actualRounds, inetOkCount, inetSamples)
                val summary = Diagnosis.MonitorSummary(
                    totalRounds = actualRounds,
                    durationSec = durationSec,
                    gatewayFailPct = if (actualRounds > 0) ((actualRounds - gwOkCount) * 100 / actualRounds) else 0,
                    internetFailPct = if (actualRounds > 0) ((actualRounds - inetOkCount) * 100 / actualRounds) else 0,
                    events = events,
                    tcpFailPct = if (actualRounds > 0) ((actualRounds - tcpOkCount) * 100 / actualRounds) else 0,
                    roams = roams
                )
                val snapshot = Diagnosis.Snapshot(
                    timeLabel = nowLabel(), conn = conn, net = net,
                    gatewayPing = gwPing, internetPing = inetPing, dns = dns,
                    aps = aps, secondHop = secondHop, monitor = summary,
                    nodeName = MeshStore.labelOf(ctx, conn.bssid),
                    dnsHijack = dnsHijack
                )
                finishReport(Diagnosis.analyze(snapshot))
            } catch (e: Exception) {
                finishError(e)
            }
        }.start()
    }

    private fun buildAggregate(host: String, total: Int, ok: Int, samples: List<Double>): PingStats {
        val loss = if (total > 0) ((total - ok) * 100.0 / total).roundToInt() else 0
        val avg = if (samples.isNotEmpty()) samples.average() else 0.0
        val jitter = if (samples.size > 1) samples.zipWithNext { a, b -> abs(b - a) }.average() else 0.0
        return PingStats(
            host = host,
            sent = total,
            received = ok,
            lossPct = loss.coerceIn(0, 100),
            minMs = samples.minOrNull() ?: 0.0,
            avgMs = round1(avg),
            maxMs = samples.maxOrNull() ?: 0.0,
            jitterMs = round1(jitter)
        )
    }

    private fun round1(v: Double): Double = (v * 10).roundToInt() / 10.0

    private fun scanNeighbors(): List<ApInfo> {
        return try {
            WifiProbe.requestScan(applicationContext)
            Thread.sleep(1600)
            WifiProbe.scan(applicationContext)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun nowLabel(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

    private fun clockLabel(ts: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ts))

    private fun mmss(sec: Int): String = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)

    // ---------- 报告渲染 ----------

    private fun levelColor(level: Diagnosis.Level): Int = when (level) {
        Diagnosis.Level.BAD -> Palette.BAD
        Diagnosis.Level.WARN -> Palette.WARN
        else -> Palette.GOOD
    }

    private fun cleanHeadline(h: String): String =
        h.removePrefix("发现问题：").removePrefix("有隐患：").ifEmpty { h }

    private fun shortTime(label: String): String =
        try {
            if (label.length >= 16) label.substring(5, 16) else label
        } catch (_: Exception) {
            label
        }

    private fun sectionTitle(title: String, right: String = ""): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(tv(title, 16f, Palette.INK, bold = true))
        row.addView(View(this), lp(0, dp(1), weight = 1f))
        if (right.isNotEmpty()) row.addView(tv(right, 11.5f, Palette.INK2))
        return row
    }

    private fun sectionHeader(title: String, right: String = ""): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(tv(title, 15f, Palette.INK, bold = true))
        row.addView(View(this), lp(0, dp(1), weight = 1f))
        if (right.isNotEmpty()) row.addView(tv(right, 11.5f, Palette.INK2))
        return row
    }

    private fun renderReport(report: Diagnosis.Report) {
        reportContainer.removeAllViews()
        val time = shortTime(report.timeLabel)

        // 1. 结论横幅
        val tone = when (report.level) {
            Diagnosis.Level.BAD -> Tone(Palette.BAD_SOFT, Palette.BAD, Palette.BAD_INK, R.drawable.ic_close, "发现问题")
            Diagnosis.Level.WARN -> Tone(Palette.WARN_SOFT, Palette.WARN, Palette.WARN_INK, R.drawable.ic_alert, "有隐患")
            else -> Tone(Palette.GOOD_SOFT, Palette.GOOD, Palette.GOOD_INK, R.drawable.ic_check, "一切正常")
        }
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(tone.soft, 24f)
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(iconBadge(tone.icon, 44, tone.solid, Color.WHITE, 22))
        val tc = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val stamp = if (time.isNotEmpty()) "${tone.tag} · 诊断时间 $time" else tone.tag
        tc.addView(tv(stamp, 11f, blend(tone.ink, 0.8f), medium = true))
        tc.addView(
            tv(cleanHeadline(report.headline), 19f, tone.ink, bold = true).apply {
                setPadding(0, dp(4), 0, 0)
                setLineSpacing(0f, 1.18f)
            }
        )
        top.addView(tc, lp(0, WRAP_CONTENT, left = 12, weight = 1f))
        hero.addView(top)
        if (report.summary.isNotEmpty()) {
            hero.addView(
                tv(report.summary, 12.5f, blend(tone.ink, 0.86f)).apply {
                    setPadding(0, dp(10), 0, 0)
                    setLineSpacing(0f, 1.35f)
                }
            )
        }
        reportContainer.addView(hero, lp())

        // 2. 分层体检
        if (report.layers.isNotEmpty()) {
            val card = whiteCard()
            val nGood = report.layers.count { it.known && it.status == Diagnosis.Level.GOOD }
            val nWarn = report.layers.count { it.known && it.status == Diagnosis.Level.WARN }
            val nBad = report.layers.count { it.known && it.status == Diagnosis.Level.BAD }
            val right = buildString {
                if (nBad > 0) append("$nBad 项异常")
                if (nWarn > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("$nWarn 项隐患")
                }
                if (nGood > 0) {
                    if (isNotEmpty()) append(" · ")
                    append("$nGood 项正常")
                }
                if (isEmpty()) append("未测")
            }
            card.addView(sectionHeader("分层体检", right))
            val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val layerIcons = intArrayOf(R.drawable.ic_wifi, R.drawable.ic_globe, R.drawable.ic_link, R.drawable.ic_search)
            val layers = report.layers
            for (r in 0 until (layers.size + 1) / 2) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0..1) {
                    val idx = r * 2 + c
                    if (idx < layers.size) {
                        val iconRes = if (idx < layerIcons.size) layerIcons[idx] else R.drawable.ic_wifi
                        row.addView(
                            layerTile(layers[idx], iconRes),
                            lp(0, MATCH_PARENT, left = if (c == 1) 8 else 0, weight = 1f)
                        )
                    } else {
                        row.addView(View(this), lp(0, dp(1), left = if (c == 1) 8 else 0, weight = 1f))
                    }
                }
                grid.addView(row, lp(top = if (r == 0) 0 else 8))
            }
            card.addView(grid, lp(top = 2))
            reportContainer.addView(card, lp(top = 12))
        }

        // 2b. 信道环境（当前信道干扰源、重叠度、推荐信道）
        report.env?.let {
            reportContainer.addView(renderEnvCard(it), lp(top = 12))
        }

        // 3. 连续监测摘要
        val mon = report.monitor
        if (mon != null) {
            val card = whiteCard()
            card.addView(sectionHeader("连续监测结果", "${mon.durationSec} 秒 · ${mon.totalRounds} 轮"))
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val a = statTile("断流次数", "${mon.events.size} 次")
            val b = statTile("网关失败率", "${mon.gatewayFailPct}%")
            val c = statTile("网页连接失败率", "${mon.tcpFailPct}%")
            row.addView(a.first, lp(0, WRAP_CONTENT, right = 8, weight = 1f))
            row.addView(b.first, lp(0, WRAP_CONTENT, right = 8, weight = 1f))
            row.addView(c.first, lp(0, WRAP_CONTENT, weight = 1f))
            card.addView(row, lp(top = 4))
            if (mon.events.isEmpty()) {
                card.addView(
                    tv("监测期间没有断流，这个时段网络是好的。", 12.5f, Palette.GOOD_INK)
                        .apply { setPadding(0, dp(10), 0, 0) }
                )
            } else {
                for (e in mon.events) {
                    val kind = when {
                        e.gatewayDown -> "连路由器都不通（无线 / 内网）"
                        e.internetDown -> "外网 ping 不通"
                        e.tcpDown -> "仅 IPv4 网页连接断（ping 正常）"
                        else -> "外网不通"
                    }
                    val line = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, dp(10), 0, 0)
                    }
                    line.addView(tv("${e.at} · 持续 ${e.durationSec} 秒", 12.5f, Palette.INK, bold = true))
                    line.addView(
                        tv(kind, 12f, Palette.INK2)
                            .apply { setPadding(0, dp(3), 0, 0) }
                    )
                    card.addView(line)
                }
            }
            reportContainer.addView(card, lp(top = 12))
        }

        // 4. 发现了什么
        if (report.findings.isNotEmpty()) {
            val bad = report.findings.count { it.level == Diagnosis.Level.BAD }
            val warn = report.findings.count { it.level == Diagnosis.Level.WARN }
            val right = when {
                bad > 0 -> "$bad 项异常" + if (warn > 0) " · $warn 项注意" else ""
                warn > 0 -> "$warn 项需注意"
                else -> "未发现异常"
            }
            reportContainer.addView(sectionTitle("发现了什么", right), lp(top = 20, bottom = 8))
            val card = whiteCard()
            report.findings.forEachIndexed { i, f ->
                if (i > 0) {
                    val d = View(this).apply { setBackgroundColor(Palette.LINE) }
                    card.addView(d, lp(h = dp(1), top = 13, bottom = 13))
                }
                val soft: Int
                val col: Int
                val icRes: Int
                when (f.level) {
                    Diagnosis.Level.BAD -> { soft = Palette.BAD_SOFT; col = Palette.BAD; icRes = R.drawable.ic_close }
                    Diagnosis.Level.WARN -> { soft = Palette.WARN_SOFT; col = Palette.WARN; icRes = R.drawable.ic_alert }
                    else -> { soft = Palette.GOOD_SOFT; col = Palette.GOOD; icRes = R.drawable.ic_check }
                }
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(iconBadge(icRes, 28, soft, col, 14))
                val cb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                cb.addView(tv(f.title, 14.5f, Palette.INK, bold = true).apply { setLineSpacing(0f, 1.25f) })
                cb.addView(
                    tv(f.detail, 12.5f, Palette.INK2).apply {
                        setPadding(0, dp(5), 0, 0)
                        setLineSpacing(0f, 1.45f)
                    }
                )
                row.addView(cb, lp(0, WRAP_CONTENT, left = 10, weight = 1f))
                card.addView(row)
            }
            reportContainer.addView(card)
        }

        // 5. 照着做
        if (report.actions.isNotEmpty()) {
            reportContainer.addView(sectionTitle("照着做，按顺序", "每改一项，回来再测"), lp(top = 20, bottom = 8))
            report.actions.forEachIndexed { i, a ->
                reportContainer.addView(actionCard(i + 1, a, true), lp(top = if (i == 0) 0 else 10))
            }
        } else if (report.level == Diagnosis.Level.GOOD && report.findings.isEmpty()) {
            val tip = whiteCard()
            tip.addView(
                tv(
                    "这次测量没有发现需要立刻处理的问题，不用改设置。如果问题还反复出现，用上面的「连续监测 3 分钟」抓一次。",
                    12.5f, Palette.INK2
                ).apply { setLineSpacing(0f, 1.45f) }
            )
            reportContainer.addView(tip, lp(top = 12))
        }

        // 6. 进一步排查
        if (report.extraActions.isNotEmpty()) {
            reportContainer.addView(sectionTitle("如果还反复出现", "进一步排查"), lp(top = 20, bottom = 8))
            report.extraActions.forEachIndexed { i, a ->
                reportContainer.addView(actionCard(i + 1, a, false), lp(top = if (i == 0) 0 else 10))
            }
        }

        // 7. 原始测量数据（默认折叠）
        val rawText = extractRaw(report.text)
        if (rawText.isNotEmpty()) {
            val rawCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = pressable(rounded(Color.WHITE, 18f, Palette.LINE, 1f), 18f, blend(Palette.PRIMARY, 0.06f))
                setPadding(dp(14), dp(12), dp(14), dp(12))
                elevation = dp(1f)
            }
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            head.addView(tv("本次测量数据", 13.5f, Palette.INK, medium = true), lp(0, WRAP_CONTENT, weight = 1f))
            val chev = ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_down)
                setColorFilter(Palette.INK3)
            }
            head.addView(chev, LinearLayout.LayoutParams(dp(18), dp(18)))
            val body = tv(rawText, 11.5f, Palette.INK2).apply {
                typeface = Typeface.create("monospace", Typeface.NORMAL)
                setLineSpacing(dp(3f), 1.25f)
                setPadding(0, dp(10), 0, dp(2))
                visibility = View.GONE
            }
            rawCard.addView(head)
            rawCard.addView(body)
            head.setOnClickListener {
                val show = body.visibility != View.VISIBLE
                body.visibility = if (show) View.VISIBLE else View.GONE
                chev.rotation = if (show) 180f else 0f
            }
            reportContainer.addView(rawCard, lp(top = 18))
        }

        // 8. 复制
        val copyBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = pressable(rounded(Color.WHITE, 16f, Palette.LINE, 1f), 16f, blend(Palette.PRIMARY, 0.08f))
            isClickable = true
            contentDescription = "复制完整报告"
            setOnClickListener { copyReport() }
        }
        val ci = ImageView(this).apply {
            setImageResource(R.drawable.ic_copy)
            setColorFilter(Palette.PRIMARY)
        }
        copyBtn.addView(ci, LinearLayout.LayoutParams(dp(16), dp(16)))
        copyBtn.addView(tv("  复制完整报告", 14f, Palette.PRIMARY, bold = true))
        reportContainer.addView(copyBtn, lp(h = dp(48), top = 14))

        reportContainer.addView(
            tv("在 WLAN 或小米 Wi-Fi App 里照做，改完再点上面的「开始诊断」对比。", 11.5f, Palette.INK3)
                .apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(10), dp(8), 0)
                    setLineSpacing(0f, 1.3f)
                },
            lp()
        )
    }

    private fun fmtScore(v: Double): String =
        if (v == v.toInt().toDouble()) v.toInt().toString() else String.format(Locale.US, "%.1f", v)

    private fun renderEnvCard(env: ChannelAdvisor.BandPlan): LinearLayout {
        val card = whiteCard()
        card.addView(sectionHeader("信道环境", "${env.band} · 信道 ${env.channel} · ${env.widthLabel}"))

        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tiles.addView(statTile("同信道干扰", "${env.sameCount} 个").first, lp(0, WRAP_CONTENT, right = 8, weight = 1f))
        tiles.addView(statTile("重叠信道", "${env.overlapCount} 个").first, lp(0, WRAP_CONTENT, right = 8, weight = 1f))
        tiles.addView(
            statTile("最强干扰", if (env.strongestRssi != 0) "${env.strongestRssi}dBm" else "—").first,
            lp(0, WRAP_CONTENT, weight = 1f)
        )
        card.addView(tiles, lp(top = 8))

        val info = buildString {
            append("周边同频段 Wi-Fi ${env.totalSameBand} 个")
            if (env.security.isNotEmpty()) append(" · 加密：${env.security}")
            append(" · 当前干扰分 ${fmtScore(env.currentScore)}")
        }
        card.addView(tv(info, 11.5f, Palette.INK3).apply { setPadding(0, dp(8), 0, 0) })
        if (env.sameApSsids.isNotEmpty()) {
            card.addView(
                tv(
                    "同一路由器的其它 SSID：${env.sameApSsids.joinToString("、")}（共享该信道，不算干扰）",
                    11.5f, Palette.INK3
                ).apply { setPadding(0, dp(4), 0, 0) }
            )
        }

        if (env.meshPeers.isNotEmpty()) {
            val text = env.meshPeers.joinToString("、") {
                "BSSID …${it.bssid.takeLast(8)} ${it.rssi}dBm（信道 ${it.channel}）"
            }
            card.addView(
                tv("同一网络的其它节点：${text}（属自家 mesh，不算干扰）", 11.5f, Palette.INK3)
                    .apply { setPadding(0, dp(4), 0, 0) }
            )
        }

        val div = View(this).apply { setBackgroundColor(Palette.LINE) }
        card.addView(div, lp(h = dp(1), top = 12, bottom = 10))

        card.addView(tv("当前信道上的干扰源", 12f, Palette.INK2, medium = true))
        if (env.interferers.isEmpty()) {
            card.addView(
                tv("当前信道暂未扫到明显干扰源。", 12.5f, Palette.GOOD_INK)
                    .apply { setPadding(0, dp(6), 0, 0) }
            )
        } else {
            env.interferers.take(6).forEachIndexed { idx, item ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, if (idx == 0) dp(8) else dp(10), 0, 0)
                }
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(
                    tv(item.name, 13f, Palette.INK, bold = true).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
                val sub = buildString {
                    append("信道 ${item.channel} · ${item.widthMhz}MHz")
                    if (item.standard.isNotEmpty()) append(" · ${item.standard}")
                    append(" · ${item.kind} ${item.overlapPct}%")
                }
                col.addView(tv(sub, 11f, Palette.INK3).apply { setPadding(0, dp(2), 0, 0) })
                row.addView(col, lp(0, WRAP_CONTENT, right = 8, weight = 1f))
                val color = when {
                    item.rssi >= -60 -> Palette.BAD
                    item.rssi >= -70 -> Palette.WARN
                    else -> Palette.INK2
                }
                row.addView(tv("${item.rssi} dBm", 13f, color, bold = true))
                card.addView(row)
            }
            if (env.interferers.size > 6) {
                card.addView(
                    tv("…另有 ${env.interferers.size - 6} 个较弱干扰源（完整列表见下方报告数据）", 11f, Palette.INK3)
                        .apply { setPadding(0, dp(8), 0, 0) }
                )
            }
        }

        val recOk = env.currentOk
        val recBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(if (recOk) Palette.GOOD_SOFT else Palette.WARN_SOFT, 14f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        recBox.addView(
            tv(
                if (recOk) "信道建议 · 当前已最优" else "信道建议",
                12f, if (recOk) Palette.GOOD_INK else Palette.WARN_INK, medium = true
            )
        )
        recBox.addView(
            tv(env.recommendNote, 12f, Palette.INK2).apply {
                setPadding(0, dp(4), 0, 0)
                setLineSpacing(0f, 1.4f)
            }
        )
        card.addView(recBox, lp(top = 12))
        return card
    }

    private fun layerTile(layer: Diagnosis.LayerCheck, iconRes: Int): LinearLayout {
        val soft: Int
        val color: Int
        when {
            !layer.known -> { soft = Palette.SOFT; color = Palette.INK3 }
            layer.status == Diagnosis.Level.BAD -> { soft = Palette.BAD_SOFT; color = Palette.BAD }
            layer.status == Diagnosis.Level.WARN -> { soft = Palette.WARN_SOFT; color = Palette.WARN }
            else -> { soft = Palette.GOOD_SOFT; color = Palette.GOOD }
        }
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(soft, 15f)
            setPadding(dp(12), dp(11), dp(12), dp(11))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val ic = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(color)
        }
        head.addView(ic, LinearLayout.LayoutParams(dp(13), dp(13)))
        head.addView(
            tv(layer.name, 11f, Palette.INK2)
                .apply { setPadding(dp(5), 0, 0, 0); maxLines = 1 }
        )
        tile.addView(head)
        val word = when {
            !layer.known -> "未测"
            layer.status == Diagnosis.Level.BAD -> "异常"
            layer.status == Diagnosis.Level.WARN -> "有隐患"
            else -> "正常"
        }
        tile.addView(tv(word, 15f, color, bold = true).apply { setPadding(0, dp(7), 0, 0) })
        tile.addView(
            tv(layer.note, 10.5f, Palette.INK2).apply {
                setPadding(0, dp(3), 0, 0)
                setLineSpacing(0f, 1.3f)
                maxLines = 2
            }
        )
        return tile
    }

    private fun actionCard(index: Int, a: Diagnosis.Action, filled: Boolean): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 18f, Palette.LINE, 1f)
            setPadding(dp(14), dp(13), dp(14), dp(14))
            elevation = dp(1f)
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val num = TextView(this).apply {
            text = index.toString()
            textSize = 13f
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(if (filled) Color.WHITE else Palette.PRIMARY)
            background = rounded(if (filled) Palette.PRIMARY else Palette.PRIMARY_SOFT, 13f)
        }
        top.addView(num, LinearLayout.LayoutParams(dp(26), dp(26)))
        top.addView(
            tv(a.title, 14.5f, Palette.INK, bold = true).apply {
                setLineSpacing(0f, 1.25f)
                setPadding(dp(10), dp(3), 0, 0)
            },
            lp(0, WRAP_CONTENT, weight = 1f)
        )
        card.addView(top)
        card.addView(actionRow("在哪", a.where, Palette.INK, 11))
        card.addView(actionRow("怎么做", a.how, Palette.INK, 8))
        card.addView(actionRow("为什么", a.why, Palette.INK2, 8))
        return card
    }

    private fun actionRow(label: String, value: String, color: Int, topMargin: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(topMargin), 0, 0)
        }
        val tag = tv(label, 10f, Palette.INK2, medium = true).apply {
            gravity = Gravity.CENTER
            background = rounded(0xFFEEF3EF.toInt(), 6f)
        }
        row.addView(tag, LinearLayout.LayoutParams(dp(44), dp(22)))
        row.addView(
            tv(value, 12.5f, color).apply {
                setLineSpacing(0f, 1.45f)
                setPadding(dp(9), dp(1), 0, 0)
            },
            lp(0, WRAP_CONTENT, weight = 1f)
        )
        return row
    }

    private fun extractRaw(text: String): String {
        val marker = "本次测量数据"
        val idx = text.indexOf(marker)
        var body = if (idx >= 0) text.substring(idx + marker.length).trim() else text.trim()
        val tail = "\n\n以上探测都在本机完成"
        val t = body.indexOf(tail)
        if (t >= 0) body = body.substring(0, t).trim()
        return body
    }

    // ---------- 报告持久化 ----------

    private fun actionsToJson(list: List<Diagnosis.Action>): JSONArray =
        JSONArray().also { arr ->
            list.forEach { a ->
                arr.put(
                    JSONObject()
                        .put("title", a.title)
                        .put("where", a.where)
                        .put("how", a.how)
                        .put("why", a.why)
                )
            }
        }

    private fun actionsFromJson(arr: JSONArray?): List<Diagnosis.Action> {
        val out = ArrayList<Diagnosis.Action>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    Diagnosis.Action(
                        o.optString("title"), o.optString("where"),
                        o.optString("how"), o.optString("why")
                    )
                )
            }
        }
        return out
    }

    private fun envToJson(e: ChannelAdvisor.BandPlan): JSONObject {
        val o = JSONObject()
        o.put("band", e.band)
        o.put("channel", e.channel)
        o.put("widthMhz", e.widthMhz)
        o.put("widthKnown", e.widthKnown)
        o.put("widthLabel", e.widthLabel)
        o.put("security", e.security)
        o.put("securityKind", e.securityKind)
        o.put("totalSameBand", e.totalSameBand)
        o.put("sameCount", e.sameCount)
        o.put("overlapCount", e.overlapCount)
        o.put("strongestRssi", e.strongestRssi)
        o.put("currentScore", e.currentScore)
        o.put("recommendChannel", e.recommendChannel)
        o.put("recommendWidthMhz", e.recommendWidthMhz)
        o.put("recommendSpan", e.recommendSpan)
        o.put("recommendDfs", e.recommendDfs)
        o.put("recommendScore", e.recommendScore)
        o.put("recommendNote", e.recommendNote)
        o.put("currentOk", e.currentOk)
        o.put("interferers", JSONArray().also { arr ->
            e.interferers.forEach { i ->
                arr.put(
                    JSONObject().put("name", i.name).put("bssid", i.bssid).put("rssi", i.rssi)
                        .put("channel", i.channel).put("widthMhz", i.widthMhz).put("standard", i.standard)
                        .put("kind", i.kind).put("overlapPct", i.overlapPct)
                )
            }
        })
        o.put("sameApSsids", JSONArray().also { arr -> e.sameApSsids.forEach { arr.put(it) } })
        o.put("meshPeers", JSONArray().also { arr ->
            e.meshPeers.forEach { m ->
                arr.put(
                    JSONObject().put("bssid", m.bssid).put("rssi", m.rssi).put("channel", m.channel)
                        .put("widthMhz", m.widthMhz).put("standard", m.standard)
                )
            }
        })
        return o
    }

    private fun envFromJson(o: JSONObject?): ChannelAdvisor.BandPlan? {
        if (o == null) return null
        val list = ArrayList<ChannelAdvisor.Interferer>()
        val arr = o.optJSONArray("interferers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(
                    ChannelAdvisor.Interferer(
                        x.optString("name"), x.optString("bssid"), x.optInt("rssi"),
                        x.optInt("channel"), x.optInt("widthMhz", 20), x.optString("standard"),
                        x.optString("kind"), x.optInt("overlapPct")
                    )
                )
            }
        }
        val ownSsids = ArrayList<String>()
        o.optJSONArray("sameApSsids")?.let { a -> for (i in 0 until a.length()) ownSsids.add(a.optString(i)) }
        val meshPeers = ArrayList<ChannelAdvisor.MeshPeer>()
        o.optJSONArray("meshPeers")?.let { a ->
            for (i in 0 until a.length()) {
                val x = a.optJSONObject(i) ?: continue
                meshPeers.add(
                    ChannelAdvisor.MeshPeer(
                        x.optString("bssid"), x.optInt("rssi"), x.optInt("channel"),
                        x.optInt("widthMhz", 20), x.optString("standard")
                    )
                )
            }
        }
        return ChannelAdvisor.BandPlan(
            band = o.optString("band"),
            channel = o.optInt("channel"),
            widthMhz = o.optInt("widthMhz"),
            widthKnown = o.optBoolean("widthKnown", false),
            widthLabel = o.optString("widthLabel"),
            security = o.optString("security"),
            securityKind = o.optString("securityKind", "unknown"),
            totalSameBand = o.optInt("totalSameBand"),
            sameCount = o.optInt("sameCount"),
            overlapCount = o.optInt("overlapCount"),
            strongestRssi = o.optInt("strongestRssi"),
            interferers = list,
            currentScore = o.optDouble("currentScore", 0.0),
            recommendChannel = o.optInt("recommendChannel"),
            recommendWidthMhz = o.optInt("recommendWidthMhz", 20),
            recommendSpan = o.optString("recommendSpan"),
            recommendDfs = o.optBoolean("recommendDfs", false),
            recommendScore = o.optDouble("recommendScore", 0.0),
            recommendNote = o.optString("recommendNote"),
            currentOk = o.optBoolean("currentOk", true),
            sameApSsids = ownSsids,
            meshPeers = meshPeers
        )
    }

    private fun saveReport(report: Diagnosis.Report) {
        try {
            val o = JSONObject()
            o.put("level", report.level.name)
            o.put("headline", report.headline)
            o.put("summary", report.summary)
            o.put("timeLabel", report.timeLabel)
            o.put("text", report.text)
            o.put("findings", JSONArray().also { arr ->
                report.findings.forEach { f ->
                    arr.put(JSONObject().put("level", f.level.name).put("title", f.title).put("detail", f.detail))
                }
            })
            o.put("actions", actionsToJson(report.actions))
            o.put("extra", actionsToJson(report.extraActions))
            o.put("layers", JSONArray().also { arr ->
                report.layers.forEach { l ->
                    arr.put(
                        JSONObject().put("name", l.name).put("status", l.status.name)
                            .put("known", l.known).put("note", l.note)
                    )
                }
            })
            report.monitor?.let { m ->
                val mo = JSONObject()
                mo.put("totalRounds", m.totalRounds)
                mo.put("durationSec", m.durationSec)
                mo.put("gatewayFailPct", m.gatewayFailPct)
                mo.put("internetFailPct", m.internetFailPct)
                mo.put("tcpFailPct", m.tcpFailPct)
                mo.put("events", JSONArray().also { arr ->
                    m.events.forEach { e ->
                        arr.put(
                            JSONObject().put("at", e.at).put("durationSec", e.durationSec)
                                .put("gatewayDown", e.gatewayDown).put("internetDown", e.internetDown)
                                .put("tcpDown", e.tcpDown)
                        )
                    }
                })
                mo.put("roams", JSONArray().also { arr ->
                    m.roams.forEach { ro ->
                        arr.put(JSONObject().put("at", ro.at).put("from", ro.from).put("to", ro.to))
                    }
                })
                o.put("monitor", mo)
            }
            report.env?.let { o.put("env", envToJson(it)) }
            getSharedPreferences("wifi_doctor", Context.MODE_PRIVATE).edit()
                .putString("report_json", o.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun loadSavedReport(): Diagnosis.Report? {
        return try {
            val s = getSharedPreferences("wifi_doctor", Context.MODE_PRIVATE)
                .getString("report_json", null) ?: return null
            val o = JSONObject(s)
            val r = Diagnosis.Report()
            r.level = Diagnosis.Level.valueOf(o.optString("level", "GOOD"))
            r.headline = o.optString("headline")
            r.summary = o.optString("summary")
            r.timeLabel = o.optString("timeLabel")
            r.text = o.optString("text")
            val fs = o.optJSONArray("findings")
            if (fs != null) {
                for (i in 0 until fs.length()) {
                    val f = fs.getJSONObject(i)
                    r.findings.add(
                        Diagnosis.Finding(
                            Diagnosis.Level.valueOf(f.optString("level", "GOOD")),
                            f.optString("title"), f.optString("detail")
                        )
                    )
                }
            }
            r.actions.addAll(actionsFromJson(o.optJSONArray("actions")))
            r.extraActions.addAll(actionsFromJson(o.optJSONArray("extra")))
            val ls = o.optJSONArray("layers")
            if (ls != null) {
                for (i in 0 until ls.length()) {
                    val l = ls.getJSONObject(i)
                    r.layers.add(
                        Diagnosis.LayerCheck(
                            l.optString("name"),
                            Diagnosis.Level.valueOf(l.optString("status", "GOOD")),
                            l.optBoolean("known", true),
                            l.optString("note")
                        )
                    )
                }
            }
            val mo = o.optJSONObject("monitor")
            if (mo != null) {
                val ev = ArrayList<Diagnosis.OutageEvent>()
                val es = mo.optJSONArray("events")
                if (es != null) {
                    for (i in 0 until es.length()) {
                        val e = es.getJSONObject(i)
                        ev.add(
                            Diagnosis.OutageEvent(
                                e.optString("at"), e.optInt("durationSec"),
                                e.optBoolean("gatewayDown"), e.optBoolean("internetDown"),
                                e.optBoolean("tcpDown")
                            )
                        )
                    }
                }
                val roamList = ArrayList<Diagnosis.RoamEvent>()
                val rs = mo.optJSONArray("roams")
                if (rs != null) {
                    for (i in 0 until rs.length()) {
                        val ro = rs.getJSONObject(i)
                        roamList.add(
                            Diagnosis.RoamEvent(ro.optString("at"), ro.optString("from"), ro.optString("to"))
                        )
                    }
                }
                r.monitor = Diagnosis.MonitorSummary(
                    mo.optInt("totalRounds"), mo.optInt("durationSec"),
                    mo.optInt("gatewayFailPct"), mo.optInt("internetFailPct"),
                    ev, mo.optInt("tcpFailPct"), roamList
                )
            }
            r.env = envFromJson(o.optJSONObject("env"))
            r
        } catch (_: Exception) {
            null
        }
    }

    private fun copyReport() {
        val text = lastReport?.text ?: ""
        if (text.isEmpty()) {
            toast("还没有报告，先点「开始诊断」")
            return
        }
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("WiFi 诊断报告", text))
            toast("完整报告已复制")
        } catch (e: Exception) {
            toast("复制失败：${e.message}")
        }
    }

    private fun showHelp() {
        AlertDialog.Builder(this)
            .setTitle("怎么用")
            .setMessage(
                "1. 站在经常出问题的地方（比如 iPad 上不了网的位置），连上家里的 Wi-Fi。\n\n" +
                    "2. 点「开始诊断」，手机不动，等约 30 秒。\n\n" +
                    "3. 看结果：最上面是结论和「分层体检」，一眼看出是哪一层（手机↔路由 / 路由↔外网 / 网页连接 / 域名解析）有问题；下面「照着做」按 1、2、3 做，每条都写了在哪改、怎么改、为什么。改完再点一次诊断对比。\n\n" +
                    "4. 如果问题只是偶尔出现，点「连续监测 3 分钟」：站在问题位置正常用手机，结束后会告诉你断了几次、断在哪一层；期间手机在 mesh 节点之间切换也会被记录下来。\n\n" +
                    "5. 想知道自己连的是哪个 mesh 节点：看首页绿色连接卡片里的「节点」一行，点进去选定「主路由 BE6500Pro」或「次卧 AX3000T」。同一个节点的 2.4G 和 5G 是两个接入点，各标记一次即可，之后会自动显示。\n\n" +
                    "6. 自动更新：每次启动会在后台检查一次新版本，有新版本时首页会出现提示，点「立即更新」下载并覆盖安装（诊断报告和 mesh 节点标记都会保留）。也可以随时点首页底部的「检查更新」手动检查。\n\n" +
                    "权限说明：读取 Wi-Fi 名称和扫描周边需要定位权限，这是 Android 的规定；自动更新需要「安装未知应用」权限。所有探测都在本机完成，不上传任何数据。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    // ---------- 自动更新 ----------

    private fun buildUpdateBanner(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(12), dp(12))
            background = pressable(
                rounded(Palette.WARN_SOFT, 18f, blend(Palette.WARN, 0.28f), 1f),
                18f,
                blend(Palette.WARN, 0.12f)
            )
            isClickable = true
            visibility = View.GONE
            contentDescription = "发现新版本"
            setOnClickListener { pendingUpdate?.let { showUpdateDialog(it) } }
        }
        card.addView(iconBadge(R.drawable.ic_download, 38, blend(Palette.WARN, 0.16f), Palette.WARN_INK, 19))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tvBannerTitle = tv("发现新版本", 14.5f, Palette.WARN_INK, bold = true)
        col.addView(tvBannerTitle)
        col.addView(
            tv("点此查看更新说明并安装", 11.5f, Palette.WARN_INK)
                .apply { setPadding(0, dp(3), 0, 0) }
        )
        card.addView(col, lp(0, WRAP_CONTENT, left = 12, weight = 1f))
        val chev = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(Palette.WARN_INK)
        }
        card.addView(chev, LinearLayout.LayoutParams(dp(17), dp(17)))
        return card
    }

    private fun buildUpdateEntry(): LinearLayout {
        val v = Updater.localVersion(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = pressable(
                rounded(Color.WHITE, 16f, Palette.LINE, 1f),
                16f,
                blend(Palette.PRIMARY, 0.06f)
            )
            isClickable = true
            contentDescription = "检查更新"
            setOnClickListener { checkUpdateManual() }
        }
        row.addView(iconBadge(R.drawable.ic_download, 32, Palette.PRIMARY_SOFT, Palette.PRIMARY, 16))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv("检查更新", 13.5f, Palette.INK, medium = true))
        tvUpdateSub = tv("当前版本 ${v.name}", 11f, Palette.INK2).apply { setPadding(0, dp(2), 0, 0) }
        col.addView(tvUpdateSub)
        row.addView(col, lp(0, WRAP_CONTENT, left = 10, weight = 1f))
        val chev = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron_right)
            setColorFilter(Palette.INK3)
        }
        row.addView(chev, LinearLayout.LayoutParams(dp(16), dp(16)))
        return row
    }

    private fun showUpdateBanner(info: Updater.UpdateInfo) {
        pendingUpdate = info
        tvBannerTitle?.text = "发现新版本 ${info.versionName}"
        updateBanner.visibility = View.VISIBLE
    }

    private fun hideUpdateBanner() {
        updateBanner.visibility = View.GONE
    }

    /** 启动时静默检查：6 小时内只自动查一次；失败不打扰用户 */
    private fun autoCheckUpdate() {
        if (isFinishing || isDestroyed) return
        val prefs = getSharedPreferences("wifi_doctor", Context.MODE_PRIVATE)
        val last = prefs.getLong("update_last_check", 0L)
        if (System.currentTimeMillis() - last < 6 * 60 * 60 * 1000L) return
        if (!updateChecking.compareAndSet(false, true)) return

        Thread {
            val res = Updater.check(this)
            handler.post {
                updateChecking.set(false)
                if (isFinishing || isDestroyed) return@post
                when (res) {
                    is Updater.CheckResult.Available -> {
                        prefs.edit().putLong("update_last_check", System.currentTimeMillis()).apply()
                        val ignored = prefs.getInt("update_ignored_code", 0)
                        val code = res.info.versionCode
                        // 点过「稍后」的同版本不再自动提醒；手动点「检查更新」仍会提示
                        if (!(code > 0 && code == ignored)) {
                            showUpdateBanner(res.info)
                            tvUpdateSub?.text = "发现新版本 ${res.info.versionName}"
                        } else {
                            tvUpdateSub?.text = "发现新版本 ${res.info.versionName} · 点此更新"
                        }
                    }
                    is Updater.CheckResult.UpToDate -> {
                        prefs.edit().putLong("update_last_check", System.currentTimeMillis()).apply()
                        tvUpdateSub?.text = "已是最新版本 ${Updater.localVersion(this).name}"
                    }
                    is Updater.CheckResult.Failed -> Unit
                }
            }
        }.start()
    }

    private fun checkUpdateManual() {
        if (updateDownloading.get()) {
            toast("正在下载更新，请稍候")
            return
        }
        if (!updateChecking.compareAndSet(false, true)) {
            toast("正在检查更新…")
            return
        }
        tvUpdateSub?.text = "正在检查更新…"
        Thread {
            val res = Updater.check(this)
            handler.post {
                updateChecking.set(false)
                if (isFinishing || isDestroyed) return@post
                when (res) {
                    is Updater.CheckResult.Available -> {
                        // 手动检查到新版本时清掉之前的「稍后」忽略
                        getSharedPreferences("wifi_doctor", Context.MODE_PRIVATE).edit()
                            .putInt("update_ignored_code", 0).apply()
                        showUpdateBanner(res.info)
                        tvUpdateSub?.text = "发现新版本 ${res.info.versionName}"
                        showUpdateDialog(res.info)
                    }
                    is Updater.CheckResult.UpToDate -> {
                        val v = Updater.localVersion(this)
                        tvUpdateSub?.text = "已是最新版本 ${v.name}"
                        toast("已是最新版本 ${v.name}")
                    }
                    is Updater.CheckResult.Failed -> {
                        tvUpdateSub?.text = "检查失败 · 点此重试"
                        showUpdateError(res.message)
                    }
                }
            }
        }.start()
    }

    private fun showUpdateError(message: String) {
        AlertDialog.Builder(this)
            .setTitle("检查更新失败")
            .setMessage(
                "连不上更新服务器（$message）。\n\n可能是当前网络无法访问更新源（内网 Gitea 镜像 / GitHub / jsDelivr）。在家时会优先走内网镜像；也可以稍后重试，或直接用浏览器打开发布页下载安装包。"
            )
            .setPositiveButton("重试") { _, _ -> checkUpdateManual() }
            .setNeutralButton("打开发布页") { _, _ -> openUpdatePage() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun openUpdatePage() {
        try {
            val url = pendingUpdate?.pageUrl?.takeIf { it.isNotBlank() } ?: Updater.RELEASES_PAGE
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (_: Exception) {
            toast("无法打开浏览器")
        }
    }

    private fun openApkInBrowser(info: Updater.UpdateInfo) {
        try {
            val url = info.apkUrls.firstOrNull() ?: info.pageUrl
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (_: Exception) {
            toast("无法打开浏览器")
        }
    }

    private fun fmtSize(b: Long): String = when {
        b >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1024.0 / 1024.0)
        b >= 1024 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
        else -> "$b B"
    }

    private fun showUpdateDialog(info: Updater.UpdateInfo) {
        updateDialog?.dismiss()
        val cur = Updater.localVersion(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 22f)
            setPadding(dp(20), dp(20), dp(20), dp(14))
        }
        box.addView(tv("发现新版本 ${info.versionName}", 19f, Palette.INK, bold = true))
        val sizeText = if (info.sizeBytes > 0) " · ${fmtSize(info.sizeBytes)}" else ""
        box.addView(
            tv("当前版本 ${cur.name} → ${info.versionName}$sizeText", 12f, Palette.INK2)
                .apply { setPadding(0, dp(5), 0, 0) }
        )

        val notes = info.notes.ifBlank { "常规改进与修复。" }
        val notesView = tv(notes, 13.5f, Palette.INK).apply {
            setPadding(0, dp(12), 0, dp(4))
            setLineSpacing(dp(3.5f), 1.15f)
        }
        val notesScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(notesView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val notesHeight = if (notes.length > 420) dp(210f).toInt() else WRAP_CONTENT
        box.addView(notesScroll, lp(h = notesHeight, top = 6))

        val progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        progressBox.addView(bar, lp(h = dp(6), top = 6))
        val progressLabel = tv("正在准备下载…", 12f, Palette.INK2).apply { setPadding(0, dp(8), 0, 0) }
        progressBox.addView(progressLabel)
        box.addView(progressBox, lp(top = 4))

        val errorText = tv("", 12f, Palette.BAD).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        box.addView(errorText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(0, dp(14), 0, 0)
        }
        val btnLater = TextView(this).apply {
            text = "稍后"
            textSize = 14f
            setTextColor(Palette.INK2)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(11), dp(16), dp(11))
            background = pressable(rounded(Palette.SOFT, 14f), 14f, blend(Palette.INK, 0.08f))
            isClickable = true
        }
        btnRow.addView(btnLater, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        val btnGo = TextView(this).apply {
            text = "立即更新"
            textSize = 14f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(26), dp(11), dp(26), dp(11))
            background = pressable(rounded(Palette.PRIMARY, 14f), 14f, white(0.22f))
            isClickable = true
        }
        btnRow.addView(btnGo, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            leftMargin = dp(10)
        })
        box.addView(btnRow, lp(top = 12))

        val wrap = FrameLayout(this).apply {
            setPadding(dp(18), dp(8), dp(18), dp(8))
            addView(box, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this)
            .setView(wrap)
            .setCancelable(false)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnDismissListener {
            if (updateDialog === dialog) updateDialog = null
        }
        updateDialog = dialog

        fun beginDownload() {
            if (!updateDownloading.compareAndSet(false, true)) return
            val cancelFlag = AtomicBoolean(false)
            activeDownloadCancel = cancelFlag
            errorText.visibility = View.GONE
            progressBox.visibility = View.VISIBLE
            bar.progress = 0
            progressLabel.text = "正在准备下载…"
            btnGo.text = "下载中…"
            btnGo.isEnabled = false
            btnGo.alpha = 0.55f
            btnLater.text = "取消下载"
            btnLater.setOnClickListener {
                cancelFlag.set(true)
                if (activeDownloadCancel === cancelFlag) activeDownloadCancel = null
                updateDownloading.set(false)
                dialog.dismiss()
                toast("已取消下载")
            }
            Thread {
                try {
                    val file = Updater.download(
                        this, info,
                        onProgress = { done, total ->
                            handler.post {
                                if (isFinishing || isDestroyed) return@post
                                val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                                bar.progress = pct
                                progressLabel.text = if (total > 0) {
                                    "正在下载 $pct%（${fmtSize(done)} / ${fmtSize(total)}）"
                                } else {
                                    "正在下载 ${fmtSize(done)}"
                                }
                            }
                        },
                        isCancelled = { cancelFlag.get() }
                    )
                    if (activeDownloadCancel === cancelFlag) {
                        activeDownloadCancel = null
                        updateDownloading.set(false)
                    }
                    handler.post {
                        if (isFinishing || isDestroyed) return@post
                        dialog.dismiss()
                        promptInstall(file)
                    }
                } catch (e: Exception) {
                    if (e is Updater.CancelException) return@Thread
                    // 已被取消/已开始新的下载，不再改动界面状态
                    if (activeDownloadCancel !== cancelFlag) return@Thread
                    activeDownloadCancel = null
                    updateDownloading.set(false)
                    handler.post {
                        if (isFinishing || isDestroyed) return@post
                        progressBox.visibility = View.GONE
                        errorText.text = "下载失败：${e.message ?: "网络异常"}"
                        errorText.visibility = View.VISIBLE
                        btnGo.text = "重试"
                        btnGo.isEnabled = true
                        btnGo.alpha = 1f
                        btnLater.text = "用浏览器下载"
                        btnLater.setOnClickListener {
                            dialog.dismiss()
                            openApkInBrowser(info)
                        }
                    }
                }
            }.start()
        }

        btnGo.setOnClickListener { beginDownload() }
        btnLater.setOnClickListener {
            // 点「稍后」：记住这个版本，自动检查不再反复显示横幅
            if (!updateDownloading.get()) {
                getSharedPreferences("wifi_doctor", Context.MODE_PRIVATE).edit()
                    .putInt("update_ignored_code", info.versionCode).apply()
                hideUpdateBanner()
                tvUpdateSub?.text = "发现新版本 ${info.versionName} · 点此更新"
            }
            dialog.dismiss()
        }

        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.92f).toInt().coerceAtMost(dp(430)),
            WRAP_CONTENT
        )
    }

    private fun promptInstall(apk: File) {
        if (!Updater.canInstall(this)) {
            pendingInstallApk = apk
            toast("请允许「WiFi 医生」安装未知应用，返回后会自动继续")
            Updater.openInstallPermission(this)
            return
        }
        if (!Updater.install(this, apk)) {
            toast("无法调起系统安装程序")
        }
    }
}
