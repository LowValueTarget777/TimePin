package org.timepin.app

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Device-only diagnostics. Never persist a server response, credentials or event data. */
internal data class SyncHealth(val lastSuccessAt: Long, val lastError: String) {
    fun label(): String {
        val success = if (lastSuccessAt == 0L) "暂无成功同步记录" else {
            val time = Instant.ofEpochMilli(lastSuccessAt).atZone(ZoneId.systemDefault())
            "上次同步成功  " + time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        }
        return if (lastError.isEmpty()) success else "$success\n同步失败 · $lastError"
    }

    companion object {
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("sync-health", Context.MODE_PRIVATE)
        private fun key(a: Account, id: String) = hash(a.origin, a.user, id)

        fun read(ctx: Context, a: Account, id: String = ""): SyncHealth {
            val prefix = key(a, id)
            val p = prefs(ctx)
            return SyncHealth(p.getLong(prefix, 0L), p.getString("$prefix.error", "").orEmpty())
        }

        fun record(ctx: Context, a: Account, id: String = "", error: Exception? = null, background: Boolean = false) {
            val prefix = key(a, id)
            val p = prefs(ctx)
            if (error != null) {
                val reason = when (error) {
                    is HttpFailure -> when (error.status) {
                        401 -> "登录已过期，请重新登录"
                        403 -> "没有访问权限"
                        else -> "服务器返回 HTTP ${error.status}"
                    }
                    is javax.net.ssl.SSLException -> "无法验证服务器的安全连接"
                    is java.net.SocketTimeoutException -> "连接超时，请重试"
                    is java.io.IOException -> "无法连接服务器，请检查网络与连接地址"
                    is IllegalArgumentException -> "日历或请求参数无效"
                    else -> "同步中断，请重试"
                }
                if (p.getString("$prefix.error", null) != reason)
                    p.edit().putString("$prefix.error", reason).apply()
                return
            }
            val now = System.currentTimeMillis()
            // Foreground polling without changes should not write on every pass.
            if (background && !p.contains("$prefix.error") && now - p.getLong(prefix, 0L) in 0L..59_999L) return
            p.edit().putLong(prefix, now).remove("$prefix.error").apply()
        }
    }
}
