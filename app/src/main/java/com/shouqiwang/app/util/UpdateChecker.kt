package com.shouqiwang.app.util

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 在线升级检查器：从 update.json 读取最新版本信息，与本机版本比对。
 *
 * ── 分发方式（GitHub Release）──
 * 新版 APK 与 update.json 都托管在 GitHub Release 上，通过公开直链访问。
 * update.json 是一个三行 JSON：
 * ```json
 * {
 *   "versionCode": 2,
 *   "versionName": "1.0.1",
 *   "apkUrl": "https://github.com/<用户>/<仓库>/releases/download/v1.0.1/app-release.apk"
 * }
 * ```
 *
 * ── 为什么不引入 OkHttp/Retrofit ──
 * 只发一个 GET 请求读 JSON，用系统自带 HttpURLConnection 就够，
 * 避免为了「检查更新」再拉一个网络库、增大 APK 体积。
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"

    /** update.json 的公开地址（GitHub 仓库主分支的原始文件直链）。 */
    private const val UPDATE_JSON_URL =
        "https://raw.githubusercontent.com/qq11118013/shouqiwang/main/update.json"

    /** 更新信息 */
    data class UpdateInfo(
        val versionCode: Long,
        val versionName: String?,
        val apkUrl: String?
    )

    /**
     * 检查是否有新版本（同步，需在后台线程调用）。
     *
     * @return 有新版本时返回 UpdateInfo，否则返回 null。
     */
    fun checkForUpdate(context: Context): UpdateInfo? {
        return try {
            val json = fetchJson()
            val info = parse(json) ?: return null
            val localCode = localVersionCode(context)
            if (info.versionCode > localCode) info else null
        } catch (e: Exception) {
            Log.w(TAG, "检查更新失败: ${e.message}")
            null
        }
    }

    private fun fetchJson(): String {
        val conn = URL(UPDATE_JSON_URL).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP $code")
            }
            conn.inputStream.bufferedReader().use(BufferedReader::readText)
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(json: String): UpdateInfo? {
        return try {
            val obj = JSONObject(json)
            val code = obj.optLong("versionCode", -1L)
            if (code <= 0) return null
            UpdateInfo(
                versionCode = code,
                versionName = obj.optString("versionName").takeIf { it.isNotBlank() },
                apkUrl = obj.optString("apkUrl").takeIf { it.isNotBlank() }
            )
        } catch (e: Exception) {
            Log.w(TAG, "解析 update.json 失败: ${e.message}")
            null
        }
    }

    /** 本机 versionCode */
    private fun localVersionCode(context: Context): Long {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
        } catch (e: PackageManager.NameNotFoundException) {
            0L
        }
    }
}
