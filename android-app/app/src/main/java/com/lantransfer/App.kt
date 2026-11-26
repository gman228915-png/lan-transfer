package com.lantransfer

import android.app.Application
import android.content.Context
import android.os.Process
import android.util.Log
import kotlin.system.exitProcess

/**
 * 全局崩溃保护：避免"打开即闪退"直接回到桌面，
 * 同时把异常栈同步保存到 SharedPreferences，下次启动时显示给用户。
 *
 * 注意：Activity 的字段初始化（构造函数）阶段崩溃时，onCreate 里的 try/catch 是拦不到的，
 * 只有 Application 级别的 UncaughtExceptionHandler 能拿到，所以这里必须尽早安装。
 */
class App : Application() {

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        installCrashHandler()
    }

    override fun onCreate() {
        super.onCreate()
        installCrashHandler()
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception in ${thread.name}", throwable)
            // 同步落盘，确保进程被杀之前日志已经写出
            saveCrash(throwable)
            try {
                previous?.uncaughtException(thread, throwable)
            } catch (_: Throwable) {
            }
            Process.killProcess(Process.myPid())
            exitProcess(1)
        }
    }

    private fun saveCrash(t: Throwable) {
        val stack = Log.getStackTraceString(t)
        val summary = buildString {
            appendLine("时间: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}")
            appendLine("机型: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            appendLine("系统: Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
            appendLine("异常: ${t.javaClass.name}: ${t.message}")
            appendLine()
            append(stack)
        }
        try {
            // commit() 同步写盘，崩溃场景下 apply() 可能来不及
            getSharedPreferences("lantransfer", MODE_PRIVATE)
                .edit()
                .putString("last_crash", summary)
                .putBoolean("has_crash", true)
                .commit()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "LanTransfer/App"
    }
}
