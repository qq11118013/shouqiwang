package com.shouqiwang.app

import android.os.Bundle
import android.view.KeyEvent
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.shouqiwang.app.util.ApkInstaller
import com.shouqiwang.app.util.UpdateChecker

/**
 * 关于系统页面：展示版本号、作者、使用协议与免责声明，并提供「检查更新」入口。
 */
class AboutActivity : AppCompatActivity() {

    private lateinit var tvVersion: TextView
    private var checking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        tvVersion = findViewById(R.id.tvVersion)

        // 动态读取版本名（来自 build.gradle 的 versionName）
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        } catch (e: Exception) {
            "1.0.0"
        }
        tvVersion.text = versionName

        findViewById<android.widget.Button>(R.id.btnCheckUpdate).setOnClickListener {
            checkUpdateManually()
        }
    }

    /**
     * 手动检查更新：有新版则弹窗下载，无新版则提示已是最新。
     */
    private fun checkUpdateManually() {
        if (checking) return
        checking = true
        Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()

        Thread {
            val info = UpdateChecker.checkForUpdate(this)
            runOnUiThread {
                checking = false
                if (info != null && !info.apkUrl.isNullOrBlank()) {
                    showUpdateDialog(info.versionName ?: "新版本", info.apkUrl!!)
                } else {
                    Toast.makeText(this, "已是最新版本", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /**
     * 弹出版本更新对话框（强制升级）。
     *
     * ── 强制升级语义 ──
     * 去掉「稍后」按钮、点外部不可关闭、按返回键也不关闭，
     * 用户只能点「立即更新」进入下载安装流程，确保升级不被跳过。
     */
    private fun showUpdateDialog(versionName: String, apkUrl: String) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("发现新版本 $versionName")
            .setMessage("检测到新版本，需要更新后才能继续使用。")
            .setPositiveButton("立即更新") { _, _ -> downloadWithProgress(apkUrl) }
            .setCancelable(false)
            .create()
        // 点外部不可关闭
        dialog.setCanceledOnTouchOutside(false)
        // 拦截返回键，禁止通过返回键跳过升级
        dialog.setOnKeyListener { _, keyCode, _ ->
            keyCode == KeyEvent.KEYCODE_BACK
        }
        dialog.show()
    }

    /**
     * 下载 APK，展示带进度条、不可取消的对话框；下载完成后自动调起安装器。
     */
    private fun downloadWithProgress(apkUrl: String) {
        val progressBar = ProgressBar(this).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        val progressText = TextView(this).apply {
            text = "正在下载 0%"
            textSize = 14f
            setPadding(0, dp(12), 0, 0)
        }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
            addView(progressBar)
            addView(progressText)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("下载更新")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        ApkInstaller.downloadAndInstall(
            this,
            apkUrl,
            onProgress = { percent ->
                progressBar.progress = percent
                progressText.text = if (percent >= 100) "下载完成，正在准备安装…" else "正在下载 $percent%"
            },
            onComplete = {
                // 下载完成，关闭进度条对话框，让用户看到系统安装器弹窗
                dialog.dismiss()
            },
            onError = { msg ->
                dialog.dismiss()
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
