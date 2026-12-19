package com.wifidoctor.app

import android.content.Context
import org.json.JSONObject

/**
 * 给接入点（BSSID）起名字，用来分辨当前连的是 mesh 的哪个节点。
 * 系统 API 只能拿到 BSSID，不能直接知道它对应主路由还是次卧节点，所以由用户标记一次、App 记住。
 * 同一个物理节点的 2.4G / 5G 是不同 BSSID，需要各标记一次。
 */
object MeshStore {
    private const val PREFS = "wifi_doctor"
    private const val KEY = "ap_labels"

    private fun load(ctx: Context): JSONObject = try {
        val raw = ctx.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "{}") ?: "{}"
        JSONObject(raw)
    } catch (_: Exception) {
        JSONObject()
    }

    private fun norm(bssid: String): String = bssid.trim().uppercase()

    fun labelOf(ctx: Context, bssid: String): String {
        if (bssid.isBlank()) return ""
        return try {
            load(ctx).optString(norm(bssid), "")
        } catch (_: Exception) {
            ""
        }
    }

    fun setLabel(ctx: Context, bssid: String, name: String) {
        if (bssid.isBlank()) return
        val o = load(ctx)
        val key = norm(bssid)
        val value = name.trim()
        try {
            if (value.isEmpty()) o.remove(key) else o.put(key, value)
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, o.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun knownNames(ctx: Context): List<String> {
        val o = load(ctx)
        val out = ArrayList<String>()
        try {
            val it = o.keys()
            while (it.hasNext()) {
                val n = o.optString(it.next(), "")
                if (n.isNotEmpty() && !out.contains(n)) out.add(n)
            }
        } catch (_: Exception) {
        }
        return out
    }
}
