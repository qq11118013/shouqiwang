package com.shouqiwang.app.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * APK 下载与安装器。
 *
 * ── 流程 ──
 * 1. 下载 APK 到应用私有目录（外部无法访问，安全）；
 * 2. 通过 FileProvider 转成可被系统安装器读取的 content:// URI；
 * 3. 调起系统安装器（ACTION_VIEW + application/vnd.android.package-archive）；
 * 4. Android 8+ 需要「安装未知来源应用」权限 —— 已授权则直接装，未授权则跳设置页引导。
 *
 * ── 为什么用 FileProvider ──
 * Android 7.0+ 禁止把私有 file:// URI 直接传给安装器，必须用 content:// URI。
 */
object ApkInstaller {

    private const val TAG = "ApkInstaller"
    private const val AUTHORITY_SUFFIX = ".fileprovider"

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 国内 GitHub 加速镜像前缀（按优先级排序）。
     * 下载时依次尝试，失败回退到 GitHub 原直链，保证国内用户也能稳定下载。
     */
    private val MIRRORS = listOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/"
    )

    /**
     * 下载并安装 APK（需在后台线程调用下载，安装跳转回主线程）。
     *
     * @param downloadUrl APK 直链
     * @param onProgress 进度回调（0~100），主线程
     * @param onError 失败回调，主线程，参数为错误提示
     */
    fun downloadAndInstall(
        context: Context,
        downloadUrl: String,
        onProgress: ((Int) -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ) {
        Thread {
            try {
                val apkFile = downloadWithFallback(context, downloadUrl) { percent ->
                    mainHandler.post { onProgress?.invoke(percent) }
                }
                mainHandler.post {
                    install(context, apkFile, onError)
                }
            } catch (e: Exception) {
                Log.e(TAG, "下载失败: ${e.message}")
                mainHandler.post {
                    onError?.invoke("下载失败：${e.message ?: "网络错误"}，请检查网络后重试")
                }
            }
        }.start()
    }

    /**
     * 带镜像回退的下载：先走国内镜像，全部失败后回退 GitHub 原链。
     */
    private fun downloadWithFallback(
        context: Context,
        url: String,
        onProgress: (Int) -> Unit
    ): File {
        // 候选地址：镜像 + 原链
        val candidates = MIRRORS.map { it + url } + url
        var lastError: Exception? = null
        for (candidate in candidates) {
            try {
                Log.i(TAG, "尝试下载: $candidate")
                return download(context, candidate, onProgress)
            } catch (e: Exception) {
                Log.w(TAG, "下载地址失败: $candidate -> ${e.message}")
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("所有下载地址均失败")
    }

    private fun download(context: Context, url: String, onProgress: (Int) -> Unit): File {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 20000
            conn.readTimeout = 120000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            // GitHub 直链会 302 重定向，需要跟随
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP $code")
            }
            val total = conn.contentLengthLong
            val apkFile = File(context.getExternalFilesDir(null), "update.apk")
            conn.inputStream.use { input ->
                FileOutputStream(apkFile).use { output ->
                    val buffer = ByteArray(8192)
                    var downloaded = 0L
                    var lastPercent = -1
                    var len = input.read(buffer)
                    while (len != -1) {
                        output.write(buffer, 0, len)
                        downloaded += len
                        if (total > 0) {
                            val percent = ((downloaded * 100) / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                        len = input.read(buffer)
                    }
                    // 兜底：total 未知时至少给出一个确定进度，避免进度条卡在 0
                    if (total <= 0 || lastPercent < 100) {
                        onProgress(100)
                    }
                }
            }
            apkFile
        } finally {
            conn.disconnect()
        }
    }

    private fun install(context: Context, apkFile: File, onError: ((String) -> Unit)?) {
        if (!apkFile.exists() || apkFile.length() == 0L) {
            onError?.invoke("APK 文件不存在")
            return
        }

        // Android 8+ 需要「安装未知来源应用」权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            promptInstallPermission(context)
            return
        }

        val uri: Uri = FileProvider.getUriForFile(
            context,
            context.packageName + AUTHORITY_SUFFIX,
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "调起安装器失败: ${e.message}")
            onError?.invoke("无法调起安装器：${e.message ?: "未知错误"}")
        }
    }

    /** 引导用户去系统设置开启「允许安装未知来源应用」 */
    private fun promptInstallPermission(context: Context) {
        Toast.makeText(context, "需要允许安装未知来源应用，请开启后重试", Toast.LENGTH_LONG).show()
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
            context.startActivity(intent)
        } catch (e: Exception) {
            // 部分设备不支持跳转，退回到应用详情页
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:${context.packageName}"))
            )
        }
    }
}
