package com.phonecloud

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File

class HubService : Service() {
    private var server: HubServer? = null
    private var disc: Discovery? = null
    private var wl: PowerManager.WakeLock? = null
    private var selfWorker: WorkerClient? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notif.startFg(this, "Hub running on port 8000")
        if (server == null) {
            val token = Core.prefs(this).getString("token", "change-me") ?: "change-me"
            val s = HubServer(Core.store(this), 8000, token, File(filesDir, "files"))
            try {
                s.start()
                server = s
                Core.hubRunning = true
                Core.log("Hub started on port 8000")
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonecloud:hub")
                w.acquire()
                wl = w
                val d = Discovery(this)
                d.register(8000, "PhoneCloud-" + Build.MODEL.replace(" ", "_"))
                disc = d
                if (Core.prefs(this).getBoolean("hub_works", false)) {
                    val c = WorkerClient(this, { "http://127.0.0.1:8000" }, token, Core.deviceName(this) + "-hub") {}
                    c.start()
                    selfWorker = c
                    Core.log("Hub also works as a worker")
                }
            } catch (e: Exception) {
                Core.log("Hub failed to start: ${e.message}")
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        selfWorker?.stop()
        selfWorker = null
        server?.stop()
        server = null
        disc?.unregister()
        disc = null
        try {
            wl?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
        }
        wl = null
        Core.hubRunning = false
        Core.log("Hub stopped")
        super.onDestroy()
    }
}
