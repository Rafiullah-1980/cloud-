package com.phonecloud

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var tokenEt: EditText
    private lateinit var hostEt: EditText
    private lateinit var hubBox: LinearLayout
    private lateinit var workerBox: LinearLayout
    private lateinit var hubInfo: TextView
    private lateinit var hubBtn: Button
    private lateinit var workerBtn: Button
    private lateinit var logTv: TextView
    private lateinit var workerInfoTv: TextView
    private var finder: Discovery? = null
    private var mode = "hub"

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun btn(t: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun label(t: String): TextView {
        val v = TextView(this)
        v.text = t
        v.setPadding(0, dp(12), 0, dp(2))
        return v
    }

    private fun watch(et: EditText, key: String) {
        et.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                prefs.edit().putString(key, s.toString().trim()).apply()
            }
        })
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Core.prefs(this)
        mode = prefs.getString("mode", "hub") ?: "hub"

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(36), dp(16), dp(16))
        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)

        val title = TextView(this)
        title.text = "Phone Cloud 2.1"
        title.textSize = 26f
        root.addView(title)

        root.addView(label("Mode"))
        val group = RadioGroup(this)
        group.orientation = RadioGroup.HORIZONTAL
        val rbHub = RadioButton(this)
        rbHub.text = "Hub"
        rbHub.id = 101
        val rbWorker = RadioButton(this)
        rbWorker.text = "Worker"
        rbWorker.id = 102
        group.addView(rbHub)
        group.addView(rbWorker)
        root.addView(group)
        if (mode == "worker") rbWorker.isChecked = true else rbHub.isChecked = true
        group.setOnCheckedChangeListener { _, id ->
            mode = if (id == 102) "worker" else "hub"
            prefs.edit().putString("mode", mode).apply()
            showMode()
        }

        root.addView(label("Token (must be the same on all phones)"))
        tokenEt = EditText(this)
        tokenEt.setSingleLine()
        tokenEt.setText(prefs.getString("token", "change-me"))
        watch(tokenEt, "token")
        root.addView(tokenEt)

        // ----- hub section -----
        hubBox = LinearLayout(this)
        hubBox.orientation = LinearLayout.VERTICAL
        hubInfo = TextView(this)
        hubInfo.textSize = 13f
        hubInfo.setTextIsSelectable(true)
        hubInfo.setPadding(0, dp(12), 0, dp(8))
        hubBox.addView(hubInfo)
        val cbHub = CheckBox(this)
        cbHub.text = "Hub also runs tasks (this phone works too; restart the hub to apply)"
        cbHub.isChecked = prefs.getBoolean("hub_works", false)
        cbHub.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("hub_works", on).apply() }
        hubBox.addView(cbHub)
        hubBtn = btn("Start hub") { toggleHub() }
        hubBox.addView(hubBtn)
        hubBox.addView(btn("Send test job (numbers, auto-split)") {
            val r = JSONObject()
            r.put("type", "sum_range")
            r.put("a", 0L)
            r.put("b", 3000000000L)
            val id = Core.store(this).createJob(r)
            Core.log("Test job $id created (sum of 0..3 billion, cut by the hub)")
        })
        hubBox.addView(btn("Send test job (JavaScript)") {
            val r = JSONObject()
            r.put("type", "js_map")
            r.put("code", "function run(x){var s=0;for(var i=0;i<20000;i++){s+=Math.sqrt(x+i)}return Math.round(s)}")
            val arr = JSONArray()
            for (i in 1..3000) arr.put(i)
            r.put("items", arr)
            val id = Core.store(this).createJob(r)
            Core.log("JavaScript test job $id created (3000 items)")
        })
        hubBox.addView(btn("Clear finished tasks") {
            Core.store(this).clearFinished()
            Core.log("Finished tasks cleared")
        })
        root.addView(hubBox)

        // ----- worker section -----
        workerBox = LinearLayout(this)
        workerBox.orientation = LinearLayout.VERTICAL
        workerBox.addView(label("Hub address (IP, example 192.168.43.1)"))
        hostEt = EditText(this)
        hostEt.setSingleLine()
        hostEt.hint = "192.168.43.1"
        hostEt.setText(prefs.getString("host", ""))
        watch(hostEt, "host")
        workerBox.addView(hostEt)
        workerBox.addView(btn("Find hub automatically") {
            finder?.stopFind()
            val d = Discovery(this)
            finder = d
            Core.log("Searching for hub...")
            d.find { host, port ->
                runOnUiThread {
                    hostEt.setText(host)
                    Core.log("Found hub $host:$port")
                }
                d.stopFind()
            }
        })
        workerBox.addView(btn("Use WiFi gateway (when hub is the hotspot)") { useGateway() })
        val cbJs = CheckBox(this)
        cbJs.text = "Allow JavaScript tasks (runs code sent by the hub)"
        cbJs.isChecked = prefs.getBoolean("js", true)
        cbJs.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("js", on).apply() }
        workerBox.addView(cbJs)
        val cbChg = CheckBox(this)
        cbChg.text = "Work only while charging"
        cbChg.isChecked = prefs.getBoolean("charging_only", false)
        cbChg.setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("charging_only", on).apply() }
        workerBox.addView(cbChg)
        workerBox.addView(label("Pause when battery is below this percent (0 = never)"))
        val batEt = EditText(this)
        batEt.setSingleLine()
        batEt.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        batEt.setText(prefs.getString("minbat", "15"))
        watch(batEt, "minbat")
        workerBox.addView(batEt)
        workerInfoTv = TextView(this)
        workerInfoTv.textSize = 13f
        workerInfoTv.setPadding(0, dp(12), 0, dp(4))
        workerBox.addView(workerInfoTv)
        workerBtn = btn("Start worker") { toggleWorker() }
        workerBox.addView(workerBtn)
        root.addView(workerBox)

        root.addView(label(""))
        root.addView(btn("Allow background running (battery)") { allowBackground() })

        root.addView(label("Log (newest first)"))
        logTv = TextView(this)
        logTv.textSize = 11f
        logTv.typeface = android.graphics.Typeface.MONOSPACE
        root.addView(logTv)

        showMode()

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun showMode() {
        hubBox.visibility = if (mode == "hub") View.VISIBLE else View.GONE
        workerBox.visibility = if (mode == "worker") View.VISIBLE else View.GONE
    }

    private fun startSvc(cls: Class<*>) {
        val i = Intent(this, cls)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
    }

    private fun toggleHub() {
        if (Core.hubRunning) {
            stopService(Intent(this, HubService::class.java))
        } else {
            startSvc(HubService::class.java)
        }
    }

    private fun toggleWorker() {
        if (Core.workerRunning) {
            stopService(Intent(this, WorkerService::class.java))
            return
        }
        if (hostEt.text.toString().trim().isEmpty()) {
            toast("Enter the hub address, or tap Find hub")
            return
        }
        startSvc(WorkerService::class.java)
    }

    private fun useGateway() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val gw = wm.dhcpInfo.gateway
            if (gw == 0) {
                toast("Not connected to WiFi")
                return
            }
            val ip = "${gw and 0xff}.${gw shr 8 and 0xff}.${gw shr 16 and 0xff}.${gw shr 24 and 0xff}"
            hostEt.setText(ip)
            Core.log("Using gateway $ip")
        } catch (e: Exception) {
            toast("Could not read gateway: ${e.message}")
        }
    }

    private fun allowBackground() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Already allowed")
        } else {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                toast("Open Settings > Battery and set this app to Unrestricted")
            }
        }
    }

    private fun localIps(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in Collections.list(ni.inetAddresses)) {
                    if (a is Inet4Address) out.add(Pair(ni.name, a.hostAddress ?: ""))
                }
            }
        } catch (e: Exception) {
        }
        return out.sortedBy {
            if (it.first.startsWith("rmnet") || it.first.startsWith("ccmni") || it.first.contains("lte")) 1 else 0
        }
    }

    private fun hubText(): String {
        val token = tokenEt.text.toString().trim()
        val sb = StringBuilder()
        sb.append("Give workers one of these addresses:\n")
        val ips = localIps()
        if (ips.isEmpty()) {
            sb.append("  (no network found - turn on WiFi or hotspot)\n")
        } else {
            for (p in ips) sb.append("  ${p.second}   (${p.first})\n")
        }
        sb.append("\nDashboard (open in any browser on the network):\n")
        if (ips.isNotEmpty()) sb.append("http://${ips[0].second}:8000/?token=$token\n")
        sb.append("\n")
        val c = Core.store(this).counts()
        sb.append("Tasks: pending ${c.optInt("pending")}, running ${c.optInt("running")}, done ${c.optInt("done")}, failed ${c.optInt("failed")}\n")
        sb.append("Jobs running: ${Core.store(this).runningJobCount()}")
        return sb.toString()
    }

    private fun refresh() {
        hubBtn.text = if (Core.hubRunning) "Stop hub" else "Start hub"
        workerBtn.text = if (Core.workerRunning) "Stop worker" else "Start worker"
        if (mode == "hub") {
            val t = hubText()
            if (hubInfo.text.toString() != t) hubInfo.text = t
        } else if (!hostEt.hasFocus()) {
            val h = prefs.getString("host", "") ?: ""
            if (h != hostEt.text.toString()) hostEt.setText(h)
        }
        if (mode == "worker") {
            val sp = Core.workerSpeed
            val t = "Status: ${Core.workerState}\n" +
                (if (sp > 0.0) "Speed score: ${"%.0f".format(sp)}   Tasks done here: ${Core.workerDone}" else "")
            if (workerInfoTv.text.toString() != t) workerInfoTv.text = t
        }
        val l = Core.logText()
        if (logTv.text.toString() != l) logTv.text = l
    }

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }
}
