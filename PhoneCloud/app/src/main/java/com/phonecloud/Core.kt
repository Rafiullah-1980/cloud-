package com.phonecloud

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Core {
    private val logs = ArrayList<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var store: Store? = null

    @Volatile var hubRunning = false
    @Volatile var workerRunning = false
    @Volatile var workerSpeed = 0.0
    @Volatile var workerState = "stopped"
    @Volatile var workerDone = 0

    @Synchronized
    fun store(ctx: Context): Store {
        if (store == null) store = Store(ctx.applicationContext)
        return store!!
    }

    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    fun log(s: String) {
        synchronized(logs) {
            logs.add(fmt.format(Date()) + "  " + s)
            while (logs.size > 150) logs.removeAt(0)
        }
    }

    fun logText(): String = synchronized(logs) { logs.asReversed().joinToString("\n") }

    fun deviceName(ctx: Context): String {
        val id = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "0000"
        val raw = Build.MODEL + "-" + id.takeLast(4)
        return raw.replace(Regex("[^A-Za-z0-9_-]"), "_")
    }
}
