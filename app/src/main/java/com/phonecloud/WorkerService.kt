package com.phonecloud

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager

class WorkerService : Service() {
    private var client: WorkerClient? = null
    private var disc: Discovery? = null
    private var wl: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notif.startFg(this, "Worker running")
        if (client == null) {
            val p = Core.prefs(this)
            val token = p.getString("token", "change-me") ?: "change-me"
            val base: () -> String = {
                val h = (p.getString("host", "") ?: "").trim()
                if (h.contains(":")) "http://$h" else "http://$h:8000"
            }
            val c = WorkerClient(this, base, token, Core.deviceName(this)) {
                // hub not reachable for a while: look for it again on the network
                Core.log("Looking for hub on the network...")
                disc?.stopFind()
                val d = Discovery(this)
                disc = d
                d.find { host, _ ->
                    p.edit().putString("host", host).apply()
                    Core.log("Hub found at $host")
                    d.stopFind()
                }
            }
            c.start()
            client = c
            Core.workerRunning = true
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonecloud:worker")
            w.acquire()
            wl = w
        }
        return START_STICKY
    }

    override fun onDestroy() {
        client?.stop()
        client = null
        disc?.stopFind()
        disc = null
        try {
            wl?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
        }
        wl = null
        Core.workerRunning = false
        super.onDestroy()
    }
}
