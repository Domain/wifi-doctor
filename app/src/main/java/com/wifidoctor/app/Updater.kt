package com.wifidoctor.app

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内自动更新（只依赖系统 API，不引入第三方库）：
 * 1. check()：依次查 version.json（局域网 Gitea 镜像 / GitHub raw / jsDelivr 镜像）和 GitHub Releases API，取最新版本与本机比较；
 *    局域网 Gitea 能连上时只看它，不再等 GitHub（外网断开也能检查更新）；连不上则快速回退到外网镜像；
 * 2. download()：按清单里的多个地址依次下载 APK 到应用私有目录，并校验大小、包名、版本与签名；
 * 3. install()：通过内置的 UpdateFileProvider 把 APK 以 content:// 交给系统安装器覆盖安装。
 */
object Updater {
    const val REPO = "Domain/wifi-doctor"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"
    const val RELEASES_API = "https://api.github.com/repos/$REPO/releases/latest"
    /** 局域网 Gitea（端口 3333 是网页/API，SSH 推送走 222 端口） */
    const val LAN_GITEA_BASE = "http://192.168.31.77:3333"
    const val LAN_MANIFEST = "$LAN_GITEA_BASE/$REPO/raw/branch/main/version.json"
    private const val USER_AGENT = "WiFiDoctor-Android"

    private data class ManifestSource(val url: String, val connectMs: Int, val readMs: Int, val lan: Boolean = false)

    /**
     * 版本清单地址：局域网 Gitea 镜像优先（1.5 秒内连不上就放弃），其次 GitHub raw 与 jsDelivr 节点。
     * 只有局域网地址走明文 HTTP，其它更新地址均为 HTTPS。
     */
    private val MANIFEST_URLS = listOf(
        ManifestSource(LAN_MANIFEST, 1500, 2500, lan = true),
        ManifestSource("https://raw.githubusercontent.com/$REPO/main/version.json", 4500, 5500),
        ManifestSource("https://cdn.jsdelivr.net/gh/$REPO@main/version.json", 4500, 5500),
        ManifestSource("https://fastly.jsdelivr.net/gh/$REPO@main/version.json", 4500, 5500),
        ManifestSource("https://gcore.jsdelivr.net/gh/$REPO@main/version.json", 4500, 5500)
    )

    data class LocalVersion(val code: Int, val name: String)

    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val notes: String,
        val apkUrls: List<String>,
        val pageUrl: String = RELEASES_PAGE,
        val sizeBytes: Long = 0L
    )

    sealed class CheckResult {
        object UpToDate : CheckResult()
        data class Available(val info: UpdateInfo) : CheckResult()
        data class Failed(val message: String) : CheckResult()
    }

    class CancelException : Exception("已取消下载")

    // ---------- 本机版本 ----------

    @Suppress("DEPRECATION")
    fun localVersion(ctx: Context): LocalVersion {
        return try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode.toInt()
            } else {
                pi.versionCode
            }
            LocalVersion(code, pi.versionName ?: "")
        } catch (_: Exception) {
            LocalVersion(0, "")
        }
    }

    /** 版本名分段比较：3.10 > 3.9；缺段按 0 处理 */
    fun compareVersionNames(a: String, b: String): Int {
        val x = numbers(a)
        val y = numbers(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val l = x.getOrElse(i) { 0 }
            val r = y.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    private fun numbers(s: String): List<Int> =
        Regex("\\d+").findAll(s).map { it.value.toIntOrNull() ?: 0 }.toList()

    private fun normalizeVersion(s: String): String =
        s.trim().removePrefix("v").removePrefix("V").trim()

    private fun isNewer(info: UpdateInfo, cur: LocalVersion): Boolean {
        if (info.versionCode > 0 && cur.code > 0) return info.versionCode > cur.code
        return compareVersionNames(info.versionName, cur.name) > 0
    }

    private fun newer(a: UpdateInfo, b: UpdateInfo): Boolean {
        if (a.versionCode > 0 && b.versionCode > 0) return a.versionCode > b.versionCode
        return compareVersionNames(a.versionName, b.versionName) > 0
    }

    // ---------- 检查更新 ----------

    fun check(ctx: Context): CheckResult {
        val cur = localVersion(ctx)
        val candidates = ArrayList<UpdateInfo>()
        var lastError: String? = null

        // 1) 版本清单（内网 Gitea 优先，其次 GitHub raw / jsDelivr，第一个成功的就用）
        var lanManifestOk = false
        for (src in MANIFEST_URLS) {
            try {
                val text = httpGetText("${src.url}?t=${System.currentTimeMillis()}", src.connectMs, src.readMs)
                candidates.add(parseManifest(text))
                if (src.lan) lanManifestOk = true
                break
            } catch (e: Exception) {
                if (lastError == null) lastError = e.message
            }
        }

        // 2) GitHub Releases API（CI 自动发布时生成，带安装包直链与更新说明）。
        //    内网 Gitea 清单已经拿到时跳过：家里断开外网也能快速完成检查。
        if (!lanManifestOk) try {
            val text = httpGetText("$RELEASES_API?t=${System.currentTimeMillis()}", 4500, 5500)
            parseRelease(text)?.let { rel ->
                // Release 正文里带有 versionCode 标记；没有时用同版本清单里的 versionCode
                val match = candidates.firstOrNull { compareVersionNames(it.versionName, rel.versionName) == 0 }
                candidates.add(
                    if (rel.versionCode <= 0 && match != null) rel.copy(versionCode = match.versionCode) else rel
                )
            }
        } catch (e: Exception) {
            if (lastError == null) lastError = e.message
        }

        if (candidates.isEmpty()) return CheckResult.Failed(lastError ?: "无法连接更新服务器")

        val best = candidates.reduce { a, b -> if (newer(a, b)) a else b }
        // 同一版本的信息合并：Release 直链放前，清单里的 raw / CDN 镜像兜底
        val sameVer = candidates.filter { compareVersionNames(it.versionName, best.versionName) == 0 }
        val urls = LinkedHashSet<String>()
        sameVer.sortedByDescending { c -> c.apkUrls.any { it.contains("/releases/download/") } }
            .forEach { c -> c.apkUrls.forEach { u -> if (u.startsWith("http://") || u.startsWith("https://")) urls.add(u) } }
        val merged = UpdateInfo(
            versionCode = sameVer.maxOfOrNull { it.versionCode } ?: best.versionCode,
            versionName = best.versionName,
            notes = sameVer.firstOrNull { it.notes.isNotBlank() }?.notes ?: "",
            apkUrls = urls.toList(),
            pageUrl = sameVer.firstOrNull { it.pageUrl.isNotBlank() }?.pageUrl ?: RELEASES_PAGE,
            sizeBytes = sameVer.maxOfOrNull { it.sizeBytes } ?: 0L
        )
        if (merged.apkUrls.isEmpty()) return CheckResult.Failed("更新清单里没有安装包地址")
        return if (isNewer(merged, cur)) CheckResult.Available(merged) else CheckResult.UpToDate
    }

    internal fun parseManifest(text: String): UpdateInfo {
        val o = JSONObject(text)
        val vc = o.optInt("versionCode", 0)
        val vn = normalizeVersion(o.optString("versionName", ""))
        if (vn.isEmpty() && vc <= 0) throw IOException("版本清单格式不正确")
        val urls = ArrayList<String>()
        val arr = o.optJSONArray("apkUrls")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val u = arr.optString(i).trim()
                if (u.startsWith("http://") || u.startsWith("https://")) urls.add(u)
            }
        }
        return UpdateInfo(
            versionCode = vc,
            versionName = vn.ifEmpty { vc.toString() },
            notes = o.optString("notes", "").trim(),
            apkUrls = urls,
            pageUrl = o.optString("pageUrl", "").trim().ifEmpty { RELEASES_PAGE },
            sizeBytes = o.optLong("size", 0L)
        )
    }

    internal fun parseRelease(text: String): UpdateInfo? {
        val o = JSONObject(text)
        if (o.optBoolean("draft", false) || o.optBoolean("prerelease", false)) return null
        val vn = normalizeVersion(o.optString("tag_name", ""))
        if (vn.isEmpty()) return null
        val body = o.optString("body", "")
        val vc = Regex("<!--\\s*wd:versionCode=(\\d+)\\s*-->").find(body)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val urls = ArrayList<String>()
        var size = 0L
        val assets = o.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val u = a.optString("browser_download_url", "").trim()
                // 允许 https，以及内网 Gitea 的明文 http（仅内网地址）
                if (u.startsWith("https://") || (u.startsWith("http://") && isPrivateHost(u))) {
                    urls.add(u)
                    if (size == 0L) size = a.optLong("size", 0L)
                }
            }
        }
        if (urls.isEmpty()) return null
        return UpdateInfo(
            versionCode = vc,
            versionName = vn,
            notes = cleanNotes(body),
            apkUrls = urls,
            pageUrl = o.optString("html_url", "").ifBlank { RELEASES_PAGE },
            sizeBytes = size
        )
    }

    /** 去掉 Release 正文里的 HTML 注释与末尾的版本/SHA 元数据，只留给人看的更新说明 */
    internal fun cleanNotes(body: String): String {
        var b = Regex("<!--[\\s\\S]*?-->").replace(body, "")
        val idx = b.indexOf("\n---\n")
        if (idx >= 0) {
            val tail = b.substring(idx + 5)
            if (tail.contains("SHA-256") || tail.contains("versionCode")) b = b.substring(0, idx)
        }
        return b.trim()
    }

    /** 是否是内网 / 本机地址：只有这类地址允许走明文 HTTP（局域网 Gitea 更新源），其它一律 HTTPS */
    internal fun isPrivateHost(url: String): Boolean {
        val host = try {
            java.net.URI(url).host ?: ""
        } catch (_: Exception) {
            ""
        }.lowercase()
        if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
        val parts = host.split(".")
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        return nums[0] == 10 ||
            (nums[0] == 192 && nums[1] == 168) ||
            (nums[0] == 172 && nums[1] in 16..31) ||
            nums[0] == 127
    }

    private fun httpGetText(url: String, connectMs: Int, readMs: Int): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs
            readTimeout = readMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Cache-Control", "no-cache")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    // ---------- 下载与校验 ----------

    fun download(
        ctx: Context,
        info: UpdateInfo,
        onProgress: (done: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean
    ): File {
        val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
        // 每次下载用独立的临时文件，取消后立刻重试也不会和旧线程互相覆盖
        val part = File(dir, "update-${System.nanoTime()}.part")
        val dest = File(dir, "update.apk")
        var lastErr: Exception? = null

        for (url in info.apkUrls) {
            if (isCancelled()) throw CancelException()
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    // 内网地址连不上时快速回退到下一个地址（例如不在家时跳过局域网 Gitea）
                    connectTimeout = if (isPrivateHost(url)) 3000 else 8000
                    readTimeout = 20000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "application/octet-stream")
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) throw IOException("HTTP $code")
                    val total = if (conn.contentLengthLong > 0) conn.contentLengthLong else info.sizeBytes
                    conn.inputStream.use { input ->
                        FileOutputStream(part).use { out ->
                            val buf = ByteArray(16 * 1024)
                            var done = 0L
                            var lastNotify = 0L
                            while (true) {
                                if (isCancelled()) throw CancelException()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val now = System.currentTimeMillis()
                                if (now - lastNotify >= 150L || (total > 0 && done >= total)) {
                                    lastNotify = now
                                    onProgress(done, total)
                                }
                            }
                        }
                    }
                } finally {
                    runCatching { conn.disconnect() }
                }
                if (part.length() < 1024L) throw IOException("下载的文件不完整")
                // 同一版本可能由内网 Gitea 与 GitHub 两个 CI 各自打包，APK 字节数可能略有差异，
                // 所以不按清单里的 size 严格比对；是否完整可信由下面的包名 / versionCode / 签名校验兜底。
                if (dest.exists()) dest.delete()
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                verify(ctx, dest, info)
                return dest
            } catch (e: CancelException) {
                runCatching { part.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { part.delete() }
                lastErr = e
            }
        }
        throw lastErr ?: IOException("没有可用的下载地址")
    }

    @Suppress("DEPRECATION")
    private fun verify(ctx: Context, apk: File, info: UpdateInfo) {
        val pm = ctx.packageManager
        val archive = try {
            pm.getPackageArchiveInfo(apk.absolutePath, 0)
        } catch (_: Exception) {
            null
        }
        // 部分系统拿不到归档信息时跳过这里，交给系统安装器校验
        if (archive == null) return
        if (archive.packageName != ctx.packageName) throw IOException("下载的安装包不是 WiFi 医生")
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode.toInt()
        } else {
            archive.versionCode
        }
        if (info.versionCode > 0 && code != info.versionCode) {
            throw IOException("安装包版本不匹配（期望 ${info.versionCode}，实际 $code）")
        }
        // 签名要和当前安装的一致，否则系统会拒绝覆盖安装
        val mine = appSignatures(pm, ctx.packageName)
        val theirs = archiveSignatures(pm, apk.absolutePath)
        if (mine.isNotEmpty() && theirs.isNotEmpty() && mine != theirs) {
            throw IOException("安装包签名与当前版本不一致，需要先卸载旧版再安装")
        }
    }

    @Suppress("DEPRECATION")
    private fun appSignatures(pm: PackageManager, pkg: String): Set<String> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val si = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                    ?: return emptySet()
                val sigs = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
                sigs?.map { it.toByteArray().digestHex() }?.toSet() ?: emptySet()
            } else {
                val pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                pi.signatures?.map { it.toByteArray().digestHex() }?.toSet() ?: emptySet()
            }
        } catch (_: Exception) {
            emptySet()
        }
    }

    @Suppress("DEPRECATION")
    private fun archiveSignatures(pm: PackageManager, path: String): Set<String> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val si = pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNING_CERTIFICATES)?.signingInfo
                    ?: return emptySet()
                val sigs = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
                sigs?.map { it.toByteArray().digestHex() }?.toSet() ?: emptySet()
            } else {
                val pi = pm.getPackageArchiveInfo(path, PackageManager.GET_SIGNATURES) ?: return emptySet()
                pi.signatures?.map { it.toByteArray().digestHex() }?.toSet() ?: emptySet()
            }
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun ByteArray.digestHex(): String =
        MessageDigest.getInstance("SHA-256").digest(this).joinToString(":") { "%02x".format(it) }

    // ---------- 安装 ----------

    /** Android 8+ 需要用户允许本应用「安装未知应用」 */
    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${ctx.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }

    fun install(ctx: Context, apk: File): Boolean {
        return try {
            val uri = Uri.parse("content://${ctx.packageName}.updates/${apk.name}")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newUri(ctx.contentResolver, "WiFi 医生更新包", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}

/** 只把自己下载的更新包（files/updates 目录里的 APK）以 content:// 共享给系统安装器 */
class UpdateFileProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("没有上下文")
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: throw FileNotFoundException("路径无效")
        if (name.isEmpty() || name.contains("..")) throw FileNotFoundException("路径无效")
        val file = File(File(ctx.filesDir, "updates"), name)
        if (!file.exists()) throw FileNotFoundException(name)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: return null
        if (name.isEmpty() || name.contains("..")) return null
        val file = File(File(ctx.filesDir, "updates"), name)
        if (!file.exists()) return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        val row = cursor.newRow()
        for (c in cols) {
            when (c) {
                OpenableColumns.DISPLAY_NAME -> row.add(name)
                OpenableColumns.SIZE -> row.add(file.length())
                else -> row.add(null)
            }
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
