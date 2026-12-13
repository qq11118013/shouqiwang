package com.shouqiwang.app

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 关于系统页面：展示版本号、作者、使用协议与免责声明。
 */
class AboutActivity : AppCompatActivity() {

    private lateinit var tvVersion: TextView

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
    }
}
