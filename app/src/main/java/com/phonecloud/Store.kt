package com.phonecloud

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID

/** What a worker tells the hub about itself (sent as HTTP headers on every call). */
class WorkerInfo(
    val name: String,
    val speed: Double,          // single-thread benchmark, millions of operations per second (0 = unknown)
    val cores: Int,
    val ramFreeMb: Long,
    val ramTotalMb: Long,
    val battery: Int,           // percent, -1 = unknown
    val charging: Boolean,
    val caps: Set<String>,      // for example "js"
    val pausedReason: String    // empty = willing to work
)

sealed class Pull {
    object Idle : Pull()
    class Pause(val reason: String) : Pull()
    class Work(val id: String, val payload: String) : Pull()
}

private class TaskRec(
    val id: String,
    val job: String?,
    val type: String,
    val payload: String,
    val status: String,
    val priority: Int,
    val weight: Double,
    val created: Long,
    val started: Long,
    val attempts: Int,
    val maxAttempts: Int,
    val needs: String,
    val memMb: Long,
    val only: String,
    val timeoutS: Int,
    val lo: Long,
    val hi: Long,
    val avoid: String,
    val worker: String
)

private class JobRec(
    val id: String,
    val type: String,
    val kind: String,
    val params: JSONObject,
    val a: Long,
    val b: Long,
    val next: Long,
    val reducer: String,
    val priority: Int,
    val status: String,
    val minChunk: Long,
    val maxChunk: Long,
    val memKb: Long,
    val needs: String,
    val created: Long,
    val result: String,
    val error: String,
    val finished: Long
)

private class WRow(
    val name: String,
    val speed: Double,
    val cores: Int,
    val ramFree: Long,
    val caps: String,
    val lastSeen: Long,
    val pausedByHub: Boolean,
    val cooldownUntil: Long,
    val state: String
) {
    val power: Double
        get() = (if (speed > 0.0) speed else 1.0) * (if (cores > 0) cores else 1)
}

private class RateRec(val rate: Double, val lastUnits: Long, val samples: Int)

private const val TCOLS =
    "id,job,type,payload,status,priority,weight,created,started,attempts,max_attempts," +
        "needs,mem_mb,only_worker,timeout_s,lo,hi,avoid,worker"
private const val JCOLS =
    "id,type,kind,params,a,b,next,reducer,priority,status,min_chunk,max_chunk,mem_kb,needs," +
        "created,result,error,finished"
private const val WCOLS = "name,speed,cores,ram_free,caps,last_seen,paused_by_hub,cooldown_until,state"

class Store(ctx: Context) : SQLiteOpenHelper(ctx, "cloud.db", null, 2) {

    private var lastClean = 0L

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("create table if not exists kv(k text primary key, v text)")
        createV2(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // version 1 only held short-lived tasks, so they are simply dropped
        db.execSQL("drop table if exists tasks")
        db.execSQL("drop table if exists workers")
        createV2(db)
    }

    private fun createV2(db: SQLiteDatabase) {
        db.execSQL(
            "create table jobs(id text primary key, type text, kind text, params text, a integer, b integer, " +
                "next integer, reducer text, priority integer, status text, result text, error text, " +
                "created integer, finished integer, min_chunk integer, max_chunk integer, mem_kb integer, needs text)"
        )
        db.execSQL(
            "create table job_items(job text, idx integer, item text, primary key(job, idx))"
        )
        db.execSQL(
            "create table tasks(id text primary key, job text, type text, payload text, status text, result text, " +
                "worker text, started integer, created integer, finished integer, priority integer, weight real, " +
                "attempts integer, max_attempts integer, needs text, mem_mb integer, only_worker text, " +
                "timeout_s integer, lo integer, hi integer, error text, avoid text, ms integer)"
        )
        db.execSQL("create index tasks_status on tasks(status)")
        db.execSQL("create index tasks_job on tasks(job)")
        db.execSQL(
            "create table runs(rid integer primary key autoincrement, task text, worker text, " +
                "started integer, beat integer, state text)"
        )
        db.execSQL("create index runs_task on runs(task)")
        db.execSQL(
            "create table workers(name text primary key, last_seen integer, done integer, speed real, cores integer, " +
                "ram_free integer, ram_total integer, battery integer, charging integer, caps text, " +
                "paused_by_hub integer, cooldown_until integer, fails integer, state text, current text)"
        )
        db.execSQL(
            "create table rates(worker text, type text, rate real, last_units integer, samples integer, " +
                "primary key(worker, type))"
        )
    }

    private fun now() = System.currentTimeMillis()

    private fun newId(): String = UUID.randomUUID().toString().substring(0, 8)

    private fun parse(s: String?): Any {
        if (s == null) return JSONObject.NULL
        return try {
            JSONObject(s)
        } catch (e: Exception) {
            s
        }
    }

    // =====================================================================
    // key / value
    // =====================================================================

    @Synchronized
    fun kvGet(k: String): String? {
        readableDatabase.rawQuery("select v from kv where k=?", arrayOf(k)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    @Synchronized
    fun kvPut(k: String, v: String) {
        val cv = ContentValues()
        cv.put("k", k)
        cv.put("v", v)
        writableDatabase.insertWithOnConflict("kv", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // =====================================================================
    // row readers
    // =====================================================================

    private fun taskFrom(c: Cursor): TaskRec = TaskRec(
        c.getString(0), c.getString(1), c.getString(2) ?: "", c.getString(3) ?: "{}", c.getString(4) ?: "",
        c.getInt(5), c.getDouble(6), c.getLong(7), c.getLong(8), c.getInt(9), c.getInt(10),
        c.getString(11) ?: "", c.getLong(12), c.getString(13) ?: "", c.getInt(14),
        c.getLong(15), c.getLong(16), c.getString(17) ?: "", c.getString(18) ?: ""
    )

    private fun jobFrom(c: Cursor): JobRec {
        val params = try {
            JSONObject(c.getString(3) ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        return JobRec(
            c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", params,
            c.getLong(4), c.getLong(5), c.getLong(6), c.getString(7) ?: "sum", c.getInt(8),
            c.getString(9) ?: "", c.getLong(10), c.getLong(11), c.getLong(12), c.getString(13) ?: "",
            c.getLong(14), c.getString(15) ?: "", c.getString(16) ?: "", c.getLong(17)
        )
    }

    private fun wrowFrom(c: Cursor): WRow = WRow(
        c.getString(0), c.getDouble(1), c.getInt(2), c.getLong(3), c.getString(4) ?: "",
        c.getLong(5), c.getInt(6) != 0, c.getLong(7), c.getString(8) ?: "ok"
    )

    private fun loadTask(id: String): TaskRec? {
        readableDatabase.rawQuery("select $TCOLS from tasks where id=?", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) taskFrom(c) else null
        }
    }

    private fun loadJob(id: String): JobRec? {
        readableDatabase.rawQuery("select $JCOLS from jobs where id=?", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) jobFrom(c) else null
        }
    }

    private fun loadWorker(name: String): WRow? {
        readableDatabase.rawQuery("select $WCOLS from workers where name=?", arrayOf(name)).use { c ->
            return if (c.moveToFirst()) wrowFrom(c) else null
        }
    }

    private fun loadRate(worker: String, type: String): RateRec? {
        readableDatabase.rawQuery(
            "select rate,last_units,samples from rates where worker=? and type=?", arrayOf(worker, type)
        ).use { c ->
            return if (c.moveToFirst()) RateRec(c.getDouble(0), c.getLong(1), c.getInt(2)) else null
        }
    }

    private fun aliveWorkers(): List<WRow> {
        val out = ArrayList<WRow>()
        val cur = now()
        readableDatabase.rawQuery(
            "select $WCOLS from workers where last_seen > ${cur - Sched.ALIVE_MS} and paused_by_hub=0 " +
                "and cooldown_until <= $cur and state not like 'paused%'", null
        ).use { c ->
            while (c.moveToNext()) out.add(wrowFrom(c))
        }
        return out
    }

    private fun liveRunCount(task: String): Int {
        readableDatabase.rawQuery(
            "select count(*) from runs where task=? and state='live'", arrayOf(task)
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun avoidFor(task: String): String {
        val names = LinkedHashSet<String>()
        readableDatabase.rawQuery(
            "select distinct worker from runs where task=? and state in ('lost','timeout','failed')", arrayOf(task)
        ).use { c ->
            while (c.moveToNext()) names.add(c.getString(0))
        }
        return names.joinToString(",")
    }

    // =====================================================================
    // workers
    // =====================================================================

    @Synchronized
    fun upsertWorker(w: WorkerInfo) {
        val db = writableDatabase
        val cur = now()
        db.execSQL(
            "insert or ignore into workers(name,last_seen,done,paused_by_hub,cooldown_until,fails,state) " +
                "values(?,?,0,0,0,0,'ok')",
            arrayOf<Any>(w.name, cur)
        )
        db.execSQL(
            "update workers set last_seen=?, cores=?, ram_free=?, ram_total=?, battery=?, charging=?, caps=?, state=? " +
                "where name=?",
            arrayOf<Any>(
                cur, w.cores, w.ramFreeMb, w.ramTotalMb, w.battery, if (w.charging) 1 else 0,
                w.caps.joinToString(","), if (w.pausedReason.isEmpty()) "ok" else "paused:" + w.pausedReason, w.name
            )
        )
        if (w.speed > 0.0) {
            db.execSQL("update workers set speed=? where name=?", arrayOf<Any>(w.speed, w.name))
        }
    }

    @Synchronized
    fun touchWorker(name: String) {
        if (name.isEmpty()) return
        val db = writableDatabase
        db.execSQL(
            "insert or ignore into workers(name,last_seen,done,paused_by_hub,cooldown_until,fails,state) " +
                "values(?,?,0,0,0,0,'ok')",
            arrayOf<Any>(name, now())
        )
        db.execSQL("update workers set last_seen=? where name=?", arrayOf<Any>(now(), name))
    }

    @Synchronized
    fun setWorkerPaused(name: String, paused: Boolean) {
        writableDatabase.execSQL(
            "update workers set paused_by_hub=?, cooldown_until=0, fails=0 where name=?",
            arrayOf<Any>(if (paused) 1 else 0, name)
        )
    }

    private fun noteWorkerFail(name: String) {
        if (name.isEmpty()) return
        val db = writableDatabase
        db.execSQL("update workers set fails=fails+1 where name=?", arrayOf<Any>(name))
        var f = 0
        db.rawQuery("select fails from workers where name=?", arrayOf(name)).use { c ->
            if (c.moveToFirst()) f = c.getInt(0)
        }
        if (f >= Sched.COOLDOWN_AFTER_FAILS) {
            db.execSQL(
                "update workers set cooldown_until=?, fails=0 where name=?",
                arrayOf<Any>(now() + Sched.COOLDOWN_MS, name)
            )
            Core.log("Worker $name rests for a minute after repeated failures")
        }
    }

    // =====================================================================
    // adding tasks and jobs
    // =====================================================================

    private fun insertTask(
        job: String?, type: String, payload: JSONObject, status: String, priority: Int, weight: Double,
        needs: String, memMb: Long, only: String, timeoutS: Int, maxAttempts: Int, lo: Long, hi: Long,
        worker: String?, attempts: Int
    ): String {
        val id = newId()
        val cur = now()
        val cv = ContentValues()
        cv.put("id", id)
        if (job != null) cv.put("job", job) else cv.putNull("job")
        cv.put("type", type)
        cv.put("payload", payload.toString())
        cv.put("status", status)
        if (worker != null) cv.put("worker", worker) else cv.putNull("worker")
        cv.put("started", if (status == "running") cur else 0L)
        cv.put("created", cur)
        cv.put("finished", 0L)
        cv.put("priority", priority)
        cv.put("weight", weight)
        cv.put("attempts", attempts)
        cv.put("max_attempts", maxAttempts)
        cv.put("needs", needs)
        cv.put("mem_mb", memMb)
        cv.put("only_worker", only)
        cv.put("timeout_s", timeoutS)
        cv.put("lo", lo)
        cv.put("hi", hi)
        cv.put("avoid", "")
        cv.put("ms", 0L)
        writableDatabase.insert("tasks", null, cv)
        return id
    }

    /** One ordinary task. Optional control fields: priority, weight, needs, mem_mb, only, timeout_s, max_attempts. */
    @Synchronized
    fun addTask(p: JSONObject): String {
        val type = p.optString("type")
        if (type.isEmpty()) throw IllegalArgumentException("task needs a type")
        val needs = if (p.has("needs")) p.optString("needs") else if (type.startsWith("js")) "js" else ""
        if (type.startsWith("js") && !p.has("timeout_s")) p.put("timeout_s", 120)
        return insertTask(
            null, type, p, "pending", p.optInt("priority", 0), p.optDouble("weight", 1.0), needs,
            p.optLong("mem_mb", 0L), onlyText(p), p.optInt("timeout_s", 0),
            p.optInt("max_attempts", Sched.DEFAULT_ATTEMPTS).coerceIn(1, 20), 0L, 0L, null, 0
        )
    }

    /** "only" may be one worker name, "a,b" or a JSON list of names. */
    private fun onlyText(o: JSONObject): String {
        val v = o.opt("only")
        if (v is JSONArray) {
            val names = ArrayList<String>()
            for (i in 0 until v.length()) names.add(v.optString(i))
            return names.joinToString(",")
        }
        return o.optString("only", "")
    }

    private fun itemText(v: Any?): String =
        if (v == null || v == JSONObject.NULL) "null"
        else if (v is String) JSONObject.quote(v)
        else v.toString()

    /**
     * One big job that the hub cuts into pieces by itself.
     * Types: sum_range, count_primes, js_range (a..b) and word_count, hash_items, js_map (items list).
     * Without "parts" the hub cuts the job while workers pull, with sizes chosen per phone.
     */
    @Synchronized
    fun createJob(req: JSONObject): String {
        val type = req.optString("type")
        val kind = when (type) {
            "sum_range", "count_primes", "js_range" -> "range"
            "word_count", "hash_items", "js_map" -> "list"
            else -> throw IllegalArgumentException(
                "job type must be one of: sum_range, count_primes, js_range, word_count, hash_items, js_map"
            )
        }
        val isJs = type.startsWith("js")
        if (isJs && req.optString("code").isEmpty()) {
            throw IllegalArgumentException("js jobs need a code field that defines function run(...)")
        }
        val params = JSONObject()
        val skip = setOf(
            "items", "a", "b", "parts", "type", "reducer", "priority", "min_chunk", "max_chunk",
            "mem_per_unit_kb", "needs"
        )
        val ks = req.keys()
        while (ks.hasNext()) {
            val k = ks.next()
            if (!skip.contains(k)) params.put(k, req.get(k))
        }
        if (isJs && !params.has("timeout_s")) params.put("timeout_s", 300)
        val onlyNames = onlyText(req)
        if (onlyNames.isNotEmpty()) params.put("only", onlyNames) else params.remove("only")

        var a = 0L
        var b = 0L
        var arr: JSONArray? = null
        if (kind == "range") {
            a = req.getLong("a")
            b = req.getLong("b")
            if (b <= a) throw IllegalArgumentException("b must be greater than a")
        } else {
            arr = req.optJSONArray("items") ?: throw IllegalArgumentException("items must be a list")
            if (arr.length() == 0) throw IllegalArgumentException("items is empty")
            b = arr.length().toLong()
        }
        val reducer = req.optString("reducer", if (type == "hash_items" || type == "js_map") "concat" else "sum")
        if (reducer !in setOf("sum", "count", "min", "max", "list", "concat", "join", "merge")) {
            throw IllegalArgumentException("reducer must be sum, count, min, max, list, concat, join or merge")
        }
        val parts = req.optInt("parts", 0).coerceIn(0, 1000)
        val needs = if (req.has("needs")) req.optString("needs") else if (isJs) "js" else ""
        val id = newId()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues()
            cv.put("id", id)
            cv.put("type", type)
            cv.put("kind", kind)
            cv.put("params", params.toString())
            cv.put("a", a)
            cv.put("b", b)
            cv.put("next", if (parts > 0) b else a)
            cv.put("reducer", reducer)
            cv.put("priority", req.optInt("priority", 0))
            cv.put("status", "running")
            cv.put("created", now())
            cv.put("finished", 0L)
            cv.put("min_chunk", req.optLong("min_chunk", 1L).coerceAtLeast(1L))
            cv.put("max_chunk", req.optLong("max_chunk", 0L))
            cv.put("mem_kb", req.optLong("mem_per_unit_kb", 0L))
            cv.put("needs", needs)
            db.insert("jobs", null, cv)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val ic = ContentValues()
                    ic.put("job", id)
                    ic.put("idx", i.toLong())
                    ic.put("item", itemText(arr.get(i)))
                    db.insert("job_items", null, ic)
                }
            }
            if (parts > 0) {
                val job = loadJob(id)!!
                val total = b - a
                val base = total / parts
                val rem = total % parts
                for (i in 0 until parts) {
                    val lo = a + base * i + minOf(i.toLong(), rem)
                    val hi = lo + base + (if (i < rem) 1L else 0L)
                    if (hi <= lo) continue
                    insertChunkTask(job, lo, hi, "pending", null)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return id
    }

    private fun basePayload(job: JobRec): JSONObject {
        val p = JSONObject()
        val ks = job.params.keys()
        while (ks.hasNext()) {
            val k = ks.next()
            p.put(k, job.params.get(k))
        }
        p.put("type", job.type)
        return p
    }

    private fun readItems(job: String, lo: Long, hi: Long, maxBytes: Long): Pair<JSONArray, Int> {
        val arr = JSONArray()
        var bytes = 0L
        var count = 0
        readableDatabase.rawQuery(
            "select item from job_items where job=? and idx>=$lo and idx<$hi order by idx", arrayOf(job)
        ).use { c ->
            while (c.moveToNext()) {
                val s = c.getString(0) ?: "null"
                if (count > 0 && bytes + s.length > maxBytes) break
                arr.put(JSONTokener(s).nextValue())
                bytes += s.length.toLong()
                count++
            }
        }
        return Pair(arr, count)
    }

    private fun chunkPayload(job: JobRec, lo: Long, hi: Long, items: JSONArray?): JSONObject {
        val p = basePayload(job)
        if (job.kind == "range") {
            p.put("a", lo)
            p.put("b", hi)
        } else {
            p.put("start", lo)
            p.put("items", items ?: readItems(job.id, lo, hi, Long.MAX_VALUE).first)
        }
        return p
    }

    private fun insertChunkTask(job: JobRec, lo: Long, hi: Long, status: String, worker: String?): String {
        val payload = chunkPayload(job, lo, hi, null)
        return insertTask(
            job.id, job.type, payload, status, job.priority, (hi - lo).toDouble(), job.needs, 0L,
            job.params.optString("only", ""),
            job.params.optInt("timeout_s", 0), Sched.DEFAULT_ATTEMPTS, lo, hi, worker, 0
        )
    }

    // =====================================================================
    // handing out work
    // =====================================================================

    private fun hasCaps(needs: String, w: WorkerInfo): Boolean {
        for (n in needs.split(",")) {
            val t = n.trim()
            if (t.isNotEmpty() && !w.caps.contains(t)) return false
        }
        return true
    }

    private fun eligible(t: TaskRec, w: WorkerInfo, alive: List<WRow>): Boolean {
        if (t.only.isNotEmpty() && !t.only.split(",").map { it.trim() }.contains(w.name)) return false
        if (t.memMb > 0 && t.memMb > w.ramFreeMb) return false
        if (!hasCaps(t.needs, w)) return false
        if (t.avoid.isNotEmpty()) {
            val bad = t.avoid.split(",")
            if (bad.contains(w.name)) {
                // only take it back if no other phone could do it
                for (o in alive) {
                    if (o.name != w.name && !bad.contains(o.name)) return false
                }
            }
        }
        return true
    }

    @Synchronized
    fun nextTask(w: WorkerInfo): Pull {
        upsertWorker(w)
        reap()
        val me = loadWorker(w.name) ?: return Pull.Idle
        val cur = now()
        if (me.pausedByHub) return Pull.Pause("paused from the dashboard")
        if (me.cooldownUntil > cur) return Pull.Pause("resting after repeated failures")
        if (w.pausedReason.isNotEmpty()) return Pull.Pause(w.pausedReason)
        if (w.battery in 0..9 && !w.charging) return Pull.Pause("battery below 10%")

        val alive = aliveWorkers()
        var maxPower = me.power
        for (a in alive) if (a.power > maxPower) maxPower = a.power
        val rel = me.power / maxPower

        val t = pickPending(w, me, alive, rel)
        if (t != null) return assign(t, w)
        val c = carve(w, me, alive, rel)
        if (c != null) return c
        val r = rescue(w, me)
        if (r != null) return r
        writableDatabase.execSQL("update workers set current=null where name=?", arrayOf<Any>(w.name))
        return Pull.Idle
    }

    private fun assign(t: TaskRec, w: WorkerInfo): Pull.Work {
        val db = writableDatabase
        val cur = now()
        db.execSQL(
            "update tasks set status='running', worker=?, started=?, attempts=attempts+1 where id=?",
            arrayOf<Any>(w.name, cur, t.id)
        )
        db.execSQL(
            "insert into runs(task,worker,started,beat,state) values(?,?,?,?,'live')",
            arrayOf<Any>(t.id, w.name, cur, cur)
        )
        db.execSQL("update workers set current=? where name=?", arrayOf<Any>(t.id, w.name))
        return Pull.Work(t.id, t.payload)
    }

    /** Ordinary or retried tasks waiting in the queue. Heavy ones prefer fast phones, light ones weak phones. */
    private fun pickPending(w: WorkerInfo, me: WRow, alive: List<WRow>, rel: Double): TaskRec? {
        val list = ArrayList<TaskRec>()
        readableDatabase.rawQuery(
            "select $TCOLS from tasks where status='pending' order by priority desc, created, rowid limit 200", null
        ).use { c ->
            while (c.moveToNext()) list.add(taskFrom(c))
        }
        if (list.isEmpty()) return null
        val cands = ArrayList<TaskRec>()
        for (t in list) if (eligible(t, w, alive)) cands.add(t)
        if (cands.isEmpty()) return null
        var avg = 0.0
        for (t in cands) avg += t.weight
        avg /= cands.size
        var stronger = false
        for (o in alive) if (o.name != w.name && o.power >= me.power * 2.0) stronger = true
        val cur = now()
        val ok = ArrayList<TaskRec>()
        for (t in cands) {
            // a weak phone leaves clearly heavy tasks for a stronger one, but not forever
            val heavy = rel < 0.5 && stronger && t.weight >= avg * 2.0 && cur - t.created < 20000L
            if (!heavy) ok.add(t)
        }
        if (ok.isEmpty()) return null
        val sorted = ok.sortedWith(Comparator<TaskRec> { x, y ->
            if (x.priority != y.priority) {
                y.priority.compareTo(x.priority)
            } else {
                val byWeight = if (rel >= 0.7) y.weight.compareTo(x.weight)
                else if (rel < 0.5) x.weight.compareTo(y.weight)
                else 0
                if (byWeight != 0) byWeight else x.created.compareTo(y.created)
            }
        })
        return sorted[0]
    }

    private fun initialRate(type: String, me: WRow, rel: Double, job: JobRec): Double {
        val hint = job.params.optDouble("unit_ms", 0.0)
        if (hint > 0.0) return 1000.0 / hint * maxOf(rel, 0.05)
        val sp = if (me.speed > 0.0) me.speed else 1.0
        val cores = if (me.cores > 0) me.cores else 1
        return when (type) {
            "sum_range" -> sp * cores * 1e6 * 0.5
            "count_primes" -> sp * cores * 1e6 * 0.0005
            "word_count" -> sp * 1e6 * 0.001
            "hash_items" -> sp * 1e6 * 0.0005
            "js_map", "js_range" -> sp * 1e6 * 0.000001
            else -> sp * 1e6 * 0.0005
        }
    }

    /** Cuts the next piece off a running job, sized for the phone that asks. */
    private fun carve(w: WorkerInfo, me: WRow, alive: List<WRow>, rel: Double): Pull.Work? {
        val db = writableDatabase
        val jobs = ArrayList<JobRec>()
        db.rawQuery(
            "select $JCOLS from jobs where status='running' and next < b order by priority desc, created", null
        ).use { c ->
            while (c.moveToNext()) jobs.add(jobFrom(c))
        }
        for (job in jobs) {
            if (!hasCaps(job.needs, w)) continue
            val onlyJob = job.params.optString("only", "")
            if (onlyJob.isNotEmpty() && !onlyJob.split(",").map { it.trim() }.contains(w.name)) continue
            val remaining = job.b - job.next
            if (remaining <= 0L) continue
            val rate = loadRate(w.name, job.type)
            val est: Double
            val target: Double
            if (rate == null) {
                est = initialRate(job.type, me, rel, job)
                target = Sched.PROBE_S
            } else {
                est = rate.rate
                target = Sched.TARGET_S
            }
            var n = minOf(est * target, 9.0e18).toLong()
            val minUnits = maxOf(job.minChunk, minOf(est * Sched.MIN_CHUNK_S, 9.0e18).toLong(), 1L)
            if (rate != null) n = minOf(n, maxOf(1L, (rate.lastUnits.toDouble() * Sched.RAMP).toLong()))
            n = maxOf(n, minUnits)
            if (job.maxChunk > 0L) n = minOf(n, job.maxChunk)
            if (job.memKb > 0L) {
                val cap = (w.ramFreeMb.toDouble() * 1024.0 * 0.4 / job.memKb.toDouble()).toLong()
                n = minOf(n, maxOf(1L, cap))
            }
            val active = if (alive.isEmpty()) 1 else alive.size
            n = minOf(n, maxOf(minUnits, remaining / (2L * active)))
            n = minOf(n, remaining)
            n = maxOf(n, 1L)

            val lo = job.next
            val hi: Long
            val payload: JSONObject
            if (job.kind == "range") {
                hi = lo + n
                payload = chunkPayload(job, lo, hi, null)
            } else {
                val maxBytes = if (job.type.startsWith("js")) 1_000_000L
                else minOf(maxOf(w.ramFreeMb, 64L) * 1_000_000L / 10L, 8_000_000L)
                val got = readItems(job.id, lo, lo + n, maxBytes)
                hi = lo + got.second
                payload = chunkPayload(job, lo, hi, got.first)
            }
            if (hi <= lo) continue
            db.execSQL("update jobs set next=? where id=?", arrayOf<Any>(hi, job.id))
            val id = insertTask(
                job.id, job.type, payload, "running", job.priority, (hi - lo).toDouble(), job.needs, 0L,
                onlyJob,
                job.params.optInt("timeout_s", 0), Sched.DEFAULT_ATTEMPTS, lo, hi, w.name, 1
            )
            val cur = now()
            db.execSQL(
                "insert into runs(task,worker,started,beat,state) values(?,?,?,?,'live')",
                arrayOf<Any>(id, w.name, cur, cur)
            )
            db.execSQL("update workers set current=? where name=?", arrayOf<Any>(id, w.name))
            return Pull.Work(id, payload.toString())
        }
        return null
    }

    /** Nothing left in the queue: a fast idle phone repeats a task that a slow phone is still working on. */
    private fun rescue(w: WorkerInfo, me: WRow): Pull.Work? {
        val cur = now()
        val tasks = LinkedHashMap<String, TaskRec>()
        val runners = HashMap<String, ArrayList<Array<Any>>>()   // task -> list of [worker, started, beat]
        readableDatabase.rawQuery(
            "select r.task, r.worker, r.started, r.beat from runs r join tasks t on t.id=r.task " +
                "where r.state='live' and t.status='running' order by r.started", null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val l = runners.getOrPut(id) { ArrayList() }
                l.add(arrayOf<Any>(c.getString(1), c.getLong(2), c.getLong(3)))
            }
        }
        for (id in runners.keys) {
            val l = runners[id] ?: continue
            if (l.size >= Sched.MAX_COPIES) continue
            var mine = false
            for (r in l) if (r[0] == w.name) mine = true
            if (mine) continue
            val t = loadTask(id) ?: continue
            if (!eligible(t, w, emptyList())) continue
            if (t.avoid.split(",").contains(w.name)) continue
            val runner = l[0]
            val runnerName = runner[0] as String
            val runStart = runner[1] as Long
            val beat = runner[2] as Long
            val rw = loadWorker(runnerName) ?: continue
            val units = t.hi - t.lo
            val rr = if (units > 0L) loadRate(runnerName, t.type) else null
            val expectedMs = if (rr != null && rr.rate > 0.0) units / rr.rate * 1000.0 else 8000.0
            val threshold = maxOf(Sched.RESCUE_MIN_MS.toDouble(), expectedMs * 1.5)
            val age = (cur - runStart).toDouble()
            val stale = cur - beat > 6000L
            if (age > threshold && (me.power >= rw.power * 1.3 || stale)) {
                tasks[id] = t
                break
            }
        }
        val pick = tasks.values.firstOrNull() ?: return null
        val db = writableDatabase
        db.execSQL(
            "insert into runs(task,worker,started,beat,state) values(?,?,?,?,'live')",
            arrayOf<Any>(pick.id, w.name, cur, cur)
        )
        db.execSQL("update workers set current=? where name=?", arrayOf<Any>(pick.id, w.name))
        Core.log("Task ${pick.id} is also started on ${w.name} (slow worker rescue)")
        return Pull.Work(pick.id, pick.payload)
    }

    // =====================================================================
    // heartbeat, results, failures
    // =====================================================================

    /** Returns false when the worker should stop (task finished elsewhere, cancelled or timed out). */
    @Synchronized
    fun heartbeat(id: String, w: WorkerInfo): Boolean {
        upsertWorker(w)
        val db = writableDatabase
        var n = 0
        db.rawQuery(
            "select count(*) from runs where task=? and worker=? and state='live'", arrayOf(id, w.name)
        ).use { c ->
            if (c.moveToFirst()) n = c.getInt(0)
        }
        if (n == 0) return false
        db.execSQL(
            "update runs set beat=? where task=? and worker=? and state='live'",
            arrayOf<Any>(now(), id, w.name)
        )
        return true
    }

    @Synchronized
    fun finishTask(id: String, result: String, worker: String, ms: Long): String {
        val t = loadTask(id) ?: return "unknown task"
        // a late result for a task that was already put back in the queue is still welcome
        if (t.status != "running" && t.status != "pending") return "ignored"
        val db = writableDatabase
        val cur = now()
        db.execSQL(
            "update tasks set status='done', result=?, worker=?, finished=?, ms=? where id=?",
            arrayOf<Any>(result, worker, cur, ms, id)
        )
        db.execSQL(
            "update runs set state='finished' where task=? and worker=? and state='live'", arrayOf<Any>(id, worker)
        )
        db.execSQL("update runs set state='superseded' where task=? and state='live'", arrayOf<Any>(id))
        db.execSQL("update workers set current=null where current=?", arrayOf<Any>(id))
        if (worker.isNotEmpty()) {
            touchWorker(worker)
            db.execSQL("update workers set done=done+1, fails=0 where name=?", arrayOf<Any>(worker))
            val units = t.hi - t.lo
            if (t.job != null && units > 0L && ms > 0L) updateRate(worker, t.type, units, ms)
        }
        if (t.job != null) maybeFinishJob(t.job)
        return "ok"
    }

    private fun updateRate(worker: String, type: String, units: Long, ms: Long) {
        val r = units.toDouble() * 1000.0 / maxOf(ms, 1L).toDouble()
        val old = loadRate(worker, type)
        val nr = if (old == null) r else 0.5 * old.rate + 0.5 * r
        val samples = (old?.samples ?: 0) + 1
        writableDatabase.execSQL(
            "insert or replace into rates(worker,type,rate,last_units,samples) values(?,?,?,?,?)",
            arrayOf<Any>(worker, type, nr, units, samples)
        )
    }

    @Synchronized
    fun failTask(id: String, worker: String, error: String, oom: Boolean, fatal: Boolean): String {
        val t = loadTask(id) ?: return "unknown task"
        if (t.status != "running" && t.status != "pending") return "ignored"
        val db = writableDatabase
        db.execSQL(
            "update runs set state='failed' where task=? and worker=? and state='live'", arrayOf<Any>(id, worker)
        )
        db.execSQL("update workers set current=null where name=? and current=?", arrayOf<Any>(worker, id))
        if (!fatal) noteWorkerFail(worker)
        if (liveRunCount(id) > 0) return "ok"      // another phone is still working on the same task
        handleFailure(t, error, oom, fatal, false)
        return "ok"
    }

    private fun handleFailure(t: TaskRec, error: String, oom: Boolean, fatal: Boolean, lost: Boolean) {
        val db = writableDatabase
        db.execSQL("update workers set current=null where current=?", arrayOf<Any>(t.id))
        if (fatal) {
            failFinal(t, error)
            return
        }
        val units = t.hi - t.lo
        if (t.job != null && units > 1L && (oom || (lost && t.attempts >= 2))) {
            splitTask(t)
            return
        }
        if (t.attempts >= t.maxAttempts) {
            failFinal(t, error)
            return
        }
        db.execSQL(
            "update tasks set status='pending', error=?, avoid=?, worker=null where id=?",
            arrayOf<Any>(error, avoidFor(t.id), t.id)
        )
        Core.log("Task ${t.id} goes back to the queue ($error)")
    }

    private fun splitTask(t: TaskRec) {
        val job = loadJob(t.job ?: return) ?: return
        val db = writableDatabase
        db.execSQL("update tasks set status='split', worker=null, finished=? where id=?", arrayOf<Any>(now(), t.id))
        db.execSQL("update runs set state='superseded' where task=? and state='live'", arrayOf<Any>(t.id))
        val mid = t.lo + (t.hi - t.lo) / 2
        insertChunkTask(job, t.lo, mid, "pending", null)
        insertChunkTask(job, mid, t.hi, "pending", null)
        Core.log("Task ${t.id} was too big or lost twice: split into two smaller tasks")
    }

    private fun failFinal(t: TaskRec, error: String) {
        val db = writableDatabase
        db.execSQL(
            "update tasks set status='failed', error=?, finished=? where id=?", arrayOf<Any>(error, now(), t.id)
        )
        db.execSQL("update runs set state='superseded' where task=? and state='live'", arrayOf<Any>(t.id))
        Core.log("Task ${t.id} failed: $error")
        if (t.job != null) failJob(t.job, "task ${t.id} failed: $error")
    }

    private fun failJob(jobId: String, error: String) {
        val db = writableDatabase
        db.execSQL(
            "update jobs set status='failed', error=?, finished=? where id=? and status='running'",
            arrayOf<Any>(error, now(), jobId)
        )
        stopJobTasks(jobId)
        Core.log("Job $jobId failed: $error")
    }

    private fun stopJobTasks(jobId: String) {
        val db = writableDatabase
        db.execSQL(
            "update runs set state='cancelled' where state='live' and task in (select id from tasks where job=?)",
            arrayOf<Any>(jobId)
        )
        db.execSQL(
            "update tasks set status='cancelled', finished=? where job=? and status in ('pending','running')",
            arrayOf<Any>(now(), jobId)
        )
        db.execSQL(
            "update workers set current=null where current in (select id from tasks where job=?)",
            arrayOf<Any>(jobId)
        )
    }

    @Synchronized
    fun cancelJob(id: String): Boolean {
        val j = loadJob(id) ?: return false
        if (j.status != "running") return false
        writableDatabase.execSQL(
            "update jobs set status='cancelled', finished=? where id=?", arrayOf<Any>(now(), id)
        )
        stopJobTasks(id)
        Core.log("Job $id cancelled")
        return true
    }

    @Synchronized
    fun cancelTask(id: String): Boolean {
        val t = loadTask(id) ?: return false
        if (t.status != "pending" && t.status != "running") return false
        val db = writableDatabase
        db.execSQL("update tasks set status='cancelled', finished=? where id=?", arrayOf<Any>(now(), id))
        db.execSQL("update runs set state='cancelled' where task=? and state='live'", arrayOf<Any>(id))
        db.execSQL("update workers set current=null where current=?", arrayOf<Any>(id))
        if (t.job != null) failJob(t.job, "task $id was cancelled")
        return true
    }

    // =====================================================================
    // housekeeping: lost workers, timeouts, finished jobs, old data
    // =====================================================================

    @Synchronized
    fun maintenance() {
        reap()
        val cur = now()
        if (cur - lastClean > 600000L) {
            lastClean = cur
            val old = cur - Sched.RETENTION_MS
            val db = writableDatabase
            db.execSQL(
                "delete from tasks where status in ('done','failed','cancelled','split') and finished>0 and " +
                    "finished<$old and (job is null or job not in (select id from jobs where status='running'))"
            )
            db.execSQL("delete from job_items where job in (select id from jobs where status<>'running' and finished>0 and finished<$old)")
            db.execSQL("delete from jobs where status<>'running' and finished>0 and finished<$old")
            db.execSQL("delete from runs where task not in (select id from tasks)")
        }
    }

    private fun reap() {
        val db = writableDatabase
        val cur = now()
        db.execSQL(
            "update runs set state='lost' where state='live' and beat < ?", arrayOf<Any>(cur - Sched.HB_TIMEOUT_MS)
        )
        val timedOut = HashSet<String>()
        db.rawQuery(
            "select id from tasks where status='running' and timeout_s>0 and started>0 and " +
                "($cur - started) > timeout_s*1000+10000", null
        ).use { c ->
            while (c.moveToNext()) timedOut.add(c.getString(0))
        }
        for (id in timedOut) {
            db.execSQL("update runs set state='timeout' where task=? and state='live'", arrayOf<Any>(id))
        }
        val orphans = ArrayList<String>()
        db.rawQuery(
            "select id from tasks where status='running' and " +
                "not exists (select 1 from runs where runs.task=tasks.id and runs.state='live')", null
        ).use { c ->
            while (c.moveToNext()) orphans.add(c.getString(0))
        }
        for (id in orphans) {
            val t = loadTask(id) ?: continue
            handleFailure(t, if (timedOut.contains(id)) "timeout" else "worker lost", false, false, true)
        }
    }

    private fun maybeFinishJob(jobId: String) {
        val job = loadJob(jobId) ?: return
        if (job.status != "running" || job.next < job.b) return
        var open = 0
        readableDatabase.rawQuery(
            "select count(*) from tasks where job=? and status in ('pending','running')", arrayOf(jobId)
        ).use { c ->
            if (c.moveToFirst()) open = c.getInt(0)
        }
        if (open > 0) return
        val res = combine(job)
        writableDatabase.execSQL(
            "update jobs set status='done', result=?, finished=? where id=?",
            arrayOf<Any>(res.toString(), now(), jobId)
        )
        Core.log("Job $jobId finished")
    }

    private fun combine(job: JobRec): JSONObject {
        val vals = ArrayList<Any?>()
        readableDatabase.rawQuery(
            "select result from tasks where job=? and status='done' order by lo", arrayOf(job.id)
        ).use { c ->
            while (c.moveToNext()) {
                val r = try {
                    JSONObject(c.getString(0) ?: "{}")
                } catch (e: Exception) {
                    JSONObject()
                }
                vals.add(if (r.has("value")) r.get("value") else JSONObject.NULL)
            }
        }
        val out = JSONObject()
        out.put("value", reduce(job.reducer, vals, job.params))
        return out
    }

    private fun numOut(d: Double): Any =
        if (d == Math.floor(d) && Math.abs(d) < 9.0e15) d.toLong() else d

    private fun reduce(kind: String, vals: List<Any?>, params: JSONObject): Any {
        return when (kind) {
            "list" -> {
                val a = JSONArray()
                for (v in vals) a.put(v ?: JSONObject.NULL)
                a
            }
            "concat" -> {
                val a = JSONArray()
                for (v in vals) {
                    if (v is JSONArray) {
                        for (i in 0 until v.length()) a.put(v.get(i))
                    } else if (v != null && v != JSONObject.NULL) {
                        a.put(v)
                    }
                }
                a
            }
            "join" -> {
                val sep = params.optString("join_sep", "")
                val sb = StringBuilder()
                var first = true
                for (v in vals) {
                    if (v == null || v == JSONObject.NULL) continue
                    if (!first) sb.append(sep)
                    sb.append(v.toString())
                    first = false
                }
                sb.toString()
            }
            "merge" -> {
                val out = JSONObject()
                for (v in vals) {
                    if (v is JSONObject) {
                        val ks = v.keys()
                        while (ks.hasNext()) {
                            val k = ks.next()
                            val nv = v.get(k)
                            val ov = out.opt(k)
                            if (ov is Number && nv is Number) out.put(k, numOut(ov.toDouble() + nv.toDouble()))
                            else out.put(k, nv)
                        }
                    }
                }
                out
            }
            "min", "max" -> {
                var best: Double? = null
                for (v in vals) {
                    if (v is Number) {
                        val d = v.toDouble()
                        val bb = best
                        if (bb == null || (kind == "min" && d < bb) || (kind == "max" && d > bb)) best = d
                    }
                }
                val bb = best
                if (bb == null) JSONObject.NULL else numOut(bb)
            }
            else -> {
                var l = 0L
                var d = 0.0
                var isD = false
                for (v in vals) {
                    if (v is Double || v is Float) {
                        isD = true
                        d += (v as Number).toDouble()
                    } else if (v is Number) {
                        l += v.toLong()
                        d += v.toDouble()
                    }
                }
                if (isD) d else l
            }
        }
    }

    // =====================================================================
    // information for the dashboard and the API
    // =====================================================================

    private fun taskJson(c: Cursor, withPayload: Boolean): JSONObject {
        val o = JSONObject()
        o.put("id", c.getString(0))
        o.put("job", c.getString(1) ?: JSONObject.NULL)
        o.put("type", c.getString(2) ?: "")
        o.put("status", c.getString(3))
        o.put("result", parse(c.getString(4)))
        o.put("worker", c.getString(5) ?: JSONObject.NULL)
        o.put("attempts", c.getInt(6))
        o.put("lo", c.getLong(7))
        o.put("hi", c.getLong(8))
        o.put("error", c.getString(9) ?: JSONObject.NULL)
        o.put("ms", c.getLong(10))
        if (withPayload) o.put("payload", parse(c.getString(11)))
        return o
    }

    @Synchronized
    fun taskInfo(id: String): JSONObject? {
        readableDatabase.rawQuery(
            "select id,job,type,status,result,worker,attempts,lo,hi,error,ms,payload from tasks where id=?",
            arrayOf(id)
        ).use { c ->
            return if (c.moveToFirst()) taskJson(c, true) else null
        }
    }

    @Synchronized
    fun listTasks(limit: Int): JSONArray {
        val arr = JSONArray()
        readableDatabase.rawQuery(
            "select id,job,type,status,result,worker,attempts,lo,hi,error,ms,payload from tasks " +
                "order by created desc, rowid desc limit $limit", null
        ).use { c ->
            while (c.moveToNext()) {
                val o = taskJson(c, false)
                val r = o.opt("result")
                if (r != null && r.toString().length > 300) o.put("result", "(large result)")
                arr.put(o)
            }
        }
        return arr
    }

    @Synchronized
    fun counts(): JSONObject {
        val o = JSONObject()
        o.put("pending", 0)
        o.put("running", 0)
        o.put("done", 0)
        o.put("failed", 0)
        readableDatabase.rawQuery("select status,count(*) from tasks group by status", null).use { c ->
            while (c.moveToNext()) o.put(c.getString(0), c.getInt(1))
        }
        return o
    }

    @Synchronized
    fun workersList(): JSONArray {
        val arr = JSONArray()
        val cur = now()
        readableDatabase.rawQuery(
            "select name,last_seen,done,speed,cores,ram_free,ram_total,battery,charging,caps,paused_by_hub," +
                "cooldown_until,state,current from workers order by name", null
        ).use { c ->
            while (c.moveToNext()) {
                val o = JSONObject()
                val ago = (cur - c.getLong(1)) / 1000
                val online = ago * 1000 < Sched.ALIVE_MS
                val st = c.getString(12) ?: "ok"
                val current = c.getString(13)
                val state = if (!online) "offline"
                else if (c.getInt(10) != 0) "paused (dashboard)"
                else if (c.getLong(11) > cur) "resting"
                else if (st.startsWith("paused")) st.replace(":", " (") + ")"
                else if (current != null) "busy"
                else "idle"
                o.put("name", c.getString(0))
                o.put("seconds_ago", ago)
                o.put("done", c.getInt(2))
                o.put("speed", Math.round(c.getDouble(3) * 10.0) / 10.0)
                o.put("cores", c.getInt(4))
                o.put("ram_free_mb", c.getLong(5))
                o.put("ram_total_mb", c.getLong(6))
                o.put("battery", c.getInt(7))
                o.put("charging", c.getInt(8) != 0)
                o.put("caps", c.getString(9) ?: "")
                o.put("paused", c.getInt(10) != 0)
                o.put("state", state)
                o.put("current", current ?: JSONObject.NULL)
                arr.put(o)
            }
        }
        return arr
    }

    private fun jobSummary(j: JobRec, full: Boolean): JSONObject {
        val o = JSONObject()
        val db = readableDatabase
        o.put("job", j.id)
        o.put("type", j.type)
        o.put("status", j.status)
        o.put("priority", j.priority)
        o.put("reducer", j.reducer)
        val total = j.b - j.a
        var doneUnits = 0L
        db.rawQuery(
            "select coalesce(sum(hi-lo),0) from tasks where job=? and status='done'", arrayOf(j.id)
        ).use { c ->
            if (c.moveToFirst()) doneUnits = c.getLong(0)
        }
        val tc = JSONObject()
        tc.put("pending", 0)
        tc.put("running", 0)
        tc.put("done", 0)
        tc.put("failed", 0)
        db.rawQuery("select status,count(*) from tasks where job=? group by status", arrayOf(j.id)).use { c ->
            while (c.moveToNext()) tc.put(c.getString(0), c.getInt(1))
        }
        val pct = if (j.status == "done") 100.0 else if (total > 0L) doneUnits * 100.0 / total else 0.0
        o.put("total_units", total)
        o.put("done_units", doneUnits)
        o.put("percent", Math.round(pct * 10.0) / 10.0)
        o.put("tasks", tc)
        val end = if (j.finished > 0L) j.finished else now()
        o.put("seconds", (end - j.created) / 1000)
        if (j.error.isNotEmpty()) o.put("error", j.error)
        if (j.status == "done") {
            if (full || j.result.length < 300) o.put("result", parse(j.result))
            else o.put("result", "(large result, open /jobs/" + j.id + ")")
        }
        if (full) {
            val per = JSONArray()
            db.rawQuery(
                "select worker,count(*),sum(hi-lo),sum(ms) from tasks where job=? and status='done' group by worker",
                arrayOf(j.id)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = JSONObject()
                    w.put("worker", c.getString(0) ?: "")
                    w.put("tasks", c.getInt(1))
                    w.put("units", c.getLong(2))
                    w.put("busy_ms", c.getLong(3))
                    per.put(w)
                }
            }
            o.put("workers", per)
        }
        return o
    }

    @Synchronized
    fun jobInfo(id: String): JSONObject? {
        val j = loadJob(id) ?: return null
        return jobSummary(j, true)
    }

    @Synchronized
    fun jobsList(limit: Int): JSONArray {
        val list = ArrayList<JobRec>()
        readableDatabase.rawQuery(
            "select $JCOLS from jobs order by created desc limit $limit", null
        ).use { c ->
            while (c.moveToNext()) list.add(jobFrom(c))
        }
        val arr = JSONArray()
        for (j in list) arr.put(jobSummary(j, false))
        return arr
    }

    @Synchronized
    fun runningJobCount(): Int {
        readableDatabase.rawQuery("select count(*) from jobs where status='running'", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun clearFinished() {
        val db = writableDatabase
        db.execSQL(
            "delete from tasks where status in ('done','failed','cancelled','split') and " +
                "(job is null or job not in (select id from jobs where status='running'))"
        )
        db.execSQL("delete from job_items where job in (select id from jobs where status<>'running')")
        db.execSQL("delete from jobs where status<>'running'")
        db.execSQL("delete from runs where task not in (select id from tasks)")
    }
}
