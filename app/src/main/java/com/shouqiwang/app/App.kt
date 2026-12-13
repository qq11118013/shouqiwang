package com.shouqiwang.app

import android.app.Application
import com.shouqiwang.app.data.AppDatabase

class App : Application() {
    companion object {
        lateinit var instance: App
            private set
    }

    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }
}
