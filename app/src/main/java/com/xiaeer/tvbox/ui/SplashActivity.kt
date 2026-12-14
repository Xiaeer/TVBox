package com.xiaeer.tvbox.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.xiaeer.tvbox.R
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.xiaeer.tvbox.util.LogUtil

class SplashActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须在 super.onCreate() 之前调用
        installSplashScreen()

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        LogUtil.i("SplashActivity created, starting MainActivity")

        // Simple splash: immediately start MainActivity
        try {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        } catch (e: Exception) {
            LogUtil.e("Error starting MainActivity", e)
        }
    }
}
