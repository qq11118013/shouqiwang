package com.shouqiwang.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.shouqiwang.app.service.KeepAliveService
import com.shouqiwang.app.util.ApkInstaller
import com.shouqiwang.app.util.AppSettings
import com.shouqiwang.app.util.ServiceStatus
import com.shouqiwang.app.util.UpdateChecker

class MainActivity : AppCompatActivity() {

    private lateinit var rowNotif: View
    private lateinit var rowAccess: View
    private lateinit var rowAutoStart: View
    private lateinit var bannerGuide: View
    private lateinit var bannerRomHint: View
    private lateinit var tvGuideTitle: TextView
    private lateinit var tvGuideBody: TextView
    private lateinit var swNotif: SwitchCompat
    private lateinit var swAccess: SwitchCompat
    private lateinit var swAutoStart: SwitchCompat
    private lateinit var swAutoGrab: SwitchCompat
    private lateinit var swSound: SwitchCompat
    private lateinit var swKeepAlive: SwitchCompat
    private lateinit var swSkipSelf: SwitchCompat
    private lateinit var etDelay: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rowNotif = findViewById(R.id.rowNotif)
        rowAccess = findViewById(R.id.rowAccess)
        rowAutoStart = findViewById(R.id.rowAutoStart)
        bannerGuide = findViewById(R.id.bannerGuide)
        bannerRomHint = findViewById(R.id.bannerRomHint)
        tvGuideTitle = findViewById(R.id.tvGuideTitle)
        tvGuideBody = findViewById(R.id.tvGuideBody)
        swNotif = findViewById(R.id.swNotif)
        swAccess = findViewById(R.id.swAccess)
        swAutoStart = findViewById(R.id.swAutoStart)
        swAutoGrab = findViewById(R.id.swAutoGrab)
        swSound = findViewById(R.id.swSound)
        swKeepAlive = findViewById(R.id.swKeepAlive)
        swSkipSelf = findViewById(R.id.swSkipSelf)
        etDelay = findViewById(R.id.etDelay)

        // 初始化延迟输入框
        etDelay.setText(AppSettings.getDelay(this).toString())

        // 自动抢开关
        swAutoGrab.isChecked = AppSettings.isAutoGrab(this)
        swAutoGrab.setOnCheckedChangeListener { _, checked ->
            AppSettings.setAutoGrab(this, checked)
        }

        // 声音开关
        swSound.isChecked = AppSettings.isSoundEnabled(this)
        swSound.setOnCheckedChangeListener { _, checked ->
            AppSettings.setSoundEnabled(this, checked)
        }

        // 后台保活开关
        swKeepAlive.isChecked = AppSettings.isKeepAliveEnabled(this)
        swKeepAlive.setOnCheckedChangeListener { _, checked ->
            AppSettings.setKeepAliveEnabled(this, checked)
            if (checked) {
                startKeepAlive()
            } else {
                stopKeepAlive()
            }
        }

        // 不抢自己发的红包开关（默认开启）
        swSkipSelf.isChecked = AppSettings.isSkipSelfRedPacket(this)
        swSkipSelf.setOnCheckedChangeListener { _, checked ->
            AppSettings.setSkipSelfRedPacket(this, checked)
        }

        // 延迟值输入框：实时保存（文本变化即持久化，避免失焦丢失）
        etDelay.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                saveDelay()
            }
        })

        // 权限行/开关点击：跳转对应设置（系统权限无法在 App 内直接切换）
        rowNotif.setOnClickListener { openNotificationListenerSettings() }
        rowAccess.setOnClickListener { openAccessibilitySettings() }
        swNotif.setOnClickListener { openNotificationListenerSettings() }
        swAccess.setOnClickListener { openAccessibilitySettings() }
        rowAutoStart.setOnClickListener { openAppDetailsSettings() }
        // 自启动开关仅作视觉引导：不可自身点击，点击事件统一由外层 row 处理跳转，避免无意义的 toggle
        swAutoStart.isClickable = false
        swAutoStart.isFocusable = false

        // 打赏 / 关于入口
        findViewById<View>(R.id.rowDonate).setOnClickListener {
            startActivity(Intent(this, DonateActivity::class.java))
        }
        findViewById<View>(R.id.rowAbout).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }

        // 小米/华为才显示拦截提示，其它品牌隐藏
        bannerRomHint.visibility =
            if (ServiceStatus.isXiaomi() || ServiceStatus.isHuawei()) View.VISIBLE else View.GONE

        // 启动时静默检查更新
        checkUpdate()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    /**
     * 启动时异步检查更新，有新版本则弹窗提示。
     * 静默进行：无更新时不做任何打扰。
     */
    private fun checkUpdate() {
        Thread {
            val info = UpdateChecker.checkForUpdate(this)
            runOnUiThread {
                if (info != null && !info.apkUrl.isNullOrBlank()) {
                    showUpdateDialog(info.versionName ?: "新版本", info.apkUrl!!)
                }
            }
        }.start()
    }

    /**
     * 弹出版本更新对话框，用户确认后进入带进度条的下载安装流程。
     */
    private fun showUpdateDialog(versionName: String, apkUrl: String) {
        AlertDialog.Builder(this)
            .setTitle("发现新版本 $versionName")
            .setMessage("检测到新版本，是否立即下载更新？")
            .setPositiveButton("立即更新") { _, _ ->
                downloadWithProgress(apkUrl)
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    /**
     * 下载 APK，展示带进度条、不可取消的对话框；下载完成后自动调起安装器。
     */
    private fun downloadWithProgress(apkUrl: String) {
        // 进度条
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
                progressText.text = "正在下载 $percent%"
            },
            onError = { msg ->
                dialog.dismiss()
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun refreshStatus() {
        val notifOn = ServiceStatus.isNotificationListenerEnabled(this)
        val accessOn = ServiceStatus.isAccessibilityEnabled(this)

        swNotif.isChecked = notifOn
        swAccess.isChecked = accessOn

        // 联动授权引导横幅：两个核心权限都开了才隐藏
        val allGranted = notifOn && accessOn
        if (allGranted) {
            bannerGuide.visibility = View.GONE
        } else {
            bannerGuide.visibility = View.VISIBLE
            tvGuideTitle.text = buildString {
                append("⚠ 还有 ")
                val missing = mutableListOf<String>()
                if (!accessOn) missing.add("「无障碍」")
                if (!notifOn) missing.add("「通知监听」")
                append(missing.joinToString("、"))
                append(" 未开启，无法抢红包")
            }
        }
    }

    private fun openNotificationListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) {
            startActivity(Intent("android.settings.NOTIFICATION_SETTINGS"))
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, "请在系统设置 > 无障碍 中开启", Toast.LENGTH_LONG).show()
        }
    }

    /** 跳转应用详情页，用于引导用户开启「自启动」 */
    private fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "请在系统设置 > 应用管理 > 手气王 中开启自启动", Toast.LENGTH_LONG).show()
        }
    }

    private fun startKeepAlive() {
        val intent = Intent(this, KeepAliveService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopKeepAlive() {
        stopService(Intent(this, KeepAliveService::class.java))
    }

    private fun saveDelay() {
        val delay = etDelay.text.toString().toLongOrNull() ?: AppSettings.DEFAULT_DELAY_MS
        AppSettings.setDelay(this, delay.coerceAtLeast(0))
    }
}
