package com.phonecloud

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Pulls tasks from the hub, runs them, sends heartbeats while working, posts results.
 * Measures its own speed, watches battery and free RAM, and retries by itself.
 */
class WorkerClient(
    private val ctx: Context,
    private val base: () -> String,
    private val token: String,
    private val name: String,
    private val onFail: () -> Unit
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var hb: ScheduledExecutorService? = null

    @Volatile
    private var current: Pair<String, Ctl>? = null

    @Volatile
    private var speed = 0.0

    @Volatile
    private var pausedNow = ""

    private fun prefs() = Core.prefs(ctx)
    private fun allowJs() = prefs().getBoolean("js", true)
    private fun minBattery() = prefs().getString("minbat", "15")?.trim()?.toIntOrNull() ?: 15
    private fun chargingOnly() = prefs().getBoolean("charging_only", false)

    fun start() {
        running = true
        val ex = Executors.newSingleThreadScheduledExecutor()
        ex.scheduleWithFixedDelay({ beat() }, Sched.HB_INTERVAL_MS, Sched.HB_INTERVAL_MS, TimeUnit.MILLISECONDS)
        hb = ex
        val t = Thread { loop() }
        thread = t
        t.start()
    }

    fun stop() {
        running = false
        current?.second?.cancel = true
        thread?.interrupt()
        hb?.shutdownNow()
        Core.workerState = "stopped"
    }

    // ---------- what this phone tells the hub ----------

    private fun battery(): Pair<Int, Boolean> {
        val i: Intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return Pair(-1, true)
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        return Pair(pct, charging)
    }

    private fun ram(): Pair<Long, Long> {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return Pair(mi.availMem / 1048576L, mi.totalMem / 1048576L)
    }

    /** Why this phone should not take new work right now ("" = fine). */
    private fun pauseReason(): String {
        val b = battery()
        if (chargingOnly() && !b.second) return "not charging"
        val min = minBattery()
        if (min > 0 && b.first in 0 until min && !b.second) return "battery below $min%"
        return ""
    }

    private fun headers(c: HttpURLConnection) {
        val b = battery()
        val r = ram()
        c.setRequestProperty("X-Token", token)
        c.setRequestProperty("X-Worker", name)
        c.setRequestProperty("X-Speed", speed.toString())
        c.setRequestProperty("X-Cores", Runtime.getRuntime().availableProcessors().toString())
        c.setRequestProperty("X-Ram-Free", r.first.toString())
        c.setRequestProperty("X-Ram-Total", r.second.toString())
        c.setRequestProperty("X-Battery", b.first.toString())
        c.setRequestProperty("X-Charging", if (b.second) "1" else "0")
        c.setRequestProperty("X-Caps", if (allowJs()) "js" else "")
        c.setRequestProperty("X-Paused", pausedNow)
    }

    // ---------- main loop ----------

    private fun loop() {
        Core.log("Worker started as $name")
        Core.workerState = "measuring speed"
        speed = Bench.run()
        Core.workerSpeed = speed
        Core.log("Speed score: ${"%.0f".format(speed)} (millions of operations per second, ${Runtime.getRuntime().availableProcessors()} cores)")
        var lastBench = System.currentTimeMillis()
        var fails = 0
        while (running) {
            try {
                if (System.currentTimeMillis() - lastBench > 15 * 60 * 1000L) {
                    speed = Bench.run()
                    Core.workerSpeed = speed
                    lastBench = System.currentTimeMillis()
                }
                pausedNow = pauseReason()
                val txt = http("GET", "/tasks/next", null, null).trim()
                if (fails > 0) Core.log("Connected to hub")
                fails = 0
                if (txt == "null" || txt.isEmpty()) {
                    Core.workerState = if (pausedNow.isEmpty()) "idle, waiting for tasks" else "paused: $pausedNow"
                    Thread.sleep(2000)
                    continue
                }
                val o = JSONObject(txt)
                if (o.optBoolean("pause")) {
                    Core.workerState = "paused: " + o.optString("reason")
                    Thread.sleep(o.optLong("retry_ms", 5000L).coerceIn(1000L, 30000L))
                    continue
                }
                execute(o)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                fails++
                Core.workerState = "hub not reachable"
                if (fails == 1 || fails % 6 == 0) Core.log("Hub not reachable: ${e.message}")
                if (fails % 6 == 3) {
                    try {
                        onFail()
                    } catch (x: Exception) {
                    }
                }
                try {
                    Thread.sleep(5000)
                } catch (x: InterruptedException) {
                    break
                }
            }
        }
        Core.workerState = "stopped"
        Core.log("Worker stopped")
    }

    private fun execute(o: JSONObject) {
        val id = o.getString("id")
        val p = o.getJSONObject("payload")
        val ctl = Ctl()
        current = Pair(id, ctl)
        val type = p.optString("type")
        Core.workerState = "running $type task $id"
        Core.log("Running task $id ($type)")
        val t0 = System.currentTimeMillis()
        var result: String? = null
        var failMsg = ""
        var oom = false
        var fatal = false
        try {
            result = TaskRunner.run(ctx, p, ctl, allowJs()).toString()
        } catch (e: TaskFail) {
            failMsg = e.message ?: "failed"
            fatal = e.fatal
            oom = e.oom
        } catch (e: OutOfMemoryError) {
            failMsg = "out of memory"
            oom = true
        } catch (e: Exception) {
            failMsg = e.toString()
        } finally {
            current = null
        }
        val ms = System.currentTimeMillis() - t0
        if (ctl.cancel) {
            Core.log("Task $id stopped (finished elsewhere or cancelled)")
            return
        }
        if (result != null) {
            postWithRetry("/tasks/$id/result", result, ms)
            Core.workerDone++
            Core.log("Done $id in $ms ms")
        } else {
            val body = JSONObject()
            body.put("error", failMsg)
            body.put("oom", oom)
            body.put("fatal", fatal)
            postWithRetry("/tasks/$id/fail", body.toString(), ms)
            Core.log("Task $id failed: $failMsg")
        }
    }

    private fun postWithRetry(path: String, body: String, ms: Long) {
        var tries = 0
        while (tries < 5 && running) {
            try {
                http("POST", path, body, ms)
                return
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                tries++
                Thread.sleep(3000L * tries)
            }
        }
        Core.log("Could not send $path to the hub")
    }

    // ---------- heartbeat ----------

    private fun beat() {
        val c = current ?: return
        try {
            val r = http("POST", "/tasks/${c.first}/heartbeat", "{}", null)
            if (JSONObject(r).optBoolean("cancel")) c.second.cancel = true
        } catch (e: Exception) {
        }
    }

    // ---------- HTTP ----------

    private fun http(method: String, path: String, body: String?, elapsedMs: Long?): String {
        val c = URL(base() + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 5000
            c.readTimeout = 15000
            headers(c)
            if (elapsedMs != null) c.setRequestProperty("X-Elapsed", elapsedMs.toString())
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            if (code !in 200..299) throw RuntimeException("HTTP $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
