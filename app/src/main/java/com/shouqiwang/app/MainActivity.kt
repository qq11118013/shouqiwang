package com.shouqiwang.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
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
    private lateinit var swNotif: SwitchCompat
    private lateinit var swAccess: SwitchCompat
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
        swNotif = findViewById(R.id.swNotif)
        swAccess = findViewById(R.id.swAccess)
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

        // 延迟值输入框：失焦时保存
        etDelay.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveDelay()
        }

        // 权限行/开关点击：跳转对应设置（系统权限无法在 App 内直接切换）
        rowNotif.setOnClickListener { openNotificationListenerSettings() }
        rowAccess.setOnClickListener { openAccessibilitySettings() }
        swNotif.setOnClickListener { openNotificationListenerSettings() }
        swAccess.setOnClickListener { openAccessibilitySettings() }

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
     * 弹出版本更新对话框，用户确认后下载安装。
     */
    private fun showUpdateDialog(versionName: String, apkUrl: String) {
        AlertDialog.Builder(this)
            .setTitle("发现新版本 $versionName")
            .setMessage("检测到新版本，是否立即下载更新？")
            .setPositiveButton("立即更新") { _, _ ->
                ApkInstaller.downloadAndInstall(
                    this,
                    apkUrl,
                    onError = { msg -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                )
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    private fun refreshStatus() {
        val notifOn = ServiceStatus.isNotificationListenerEnabled(this)
        val accessOn = ServiceStatus.isAccessibilityEnabled(this)

        swNotif.isChecked = notifOn
        swAccess.isChecked = accessOn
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
        val delay = etDelay.text.toString().toLongOrNull() ?: 0L
        AppSettings.setDelay(this, delay.coerceAtLeast(0))
    }
}
