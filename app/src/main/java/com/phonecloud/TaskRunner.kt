package com.phonecloud

import android.content.Context
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

/** Failure of one task. fatal = retrying elsewhere will not help. oom = ran out of memory. */
class TaskFail(msg: String, val fatal: Boolean = true, val oom: Boolean = false) : Exception(msg)

/** Lets the heartbeat thread stop a running task (another phone finished it first, or it was cancelled). */
class Ctl {
    @Volatile
    var cancel = false
}

object Bench {
    @Volatile
    var sink = 0L

    /** About 0.3 seconds of single-thread work. Returns millions of operations per second. */
    fun run(): Double {
        val t0 = System.nanoTime()
        val limit = t0 + 300_000_000L
        var x = 1L
        var n = 0L
        while (true) {
            var i = 0
            while (i < 1_000_000) {
                x = x * 6364136223846793005L + 1442695040888963407L
                i++
            }
            n += 1_000_000L
            if (System.nanoTime() >= limit) break
        }
        sink = x
        val sec = (System.nanoTime() - t0) / 1e9
        return n / sec / 1e6
    }
}

object TaskRunner {

    @Volatile
    private var js: JsEngine? = null

    private fun engine(ctx: Context): JsEngine {
        synchronized(this) {
            val e = js ?: JsEngine(ctx.applicationContext)
            js = e
            return e
        }
    }

    fun run(ctx: Context, p: JSONObject, ctl: Ctl, allowJs: Boolean): JSONObject {
        val out = JSONObject()
        val type = p.optString("type")
        when (type) {
            "sum_range" -> {
                out.put("value", parallel(p.getLong("a"), p.getLong("b"), ctl) { lo, hi, c -> sumRange(lo, hi, c) })
            }
            "count_primes" -> {
                out.put("value", parallel(p.getLong("a"), p.getLong("b"), ctl) { lo, hi, c -> countPrimes(lo, hi, c) })
            }
            "hash_text" -> out.put("sha256", sha256(p.optString("text")))
            "hash_items" -> {
                val items = p.getJSONArray("items")
                val arr = org.json.JSONArray()
                for (i in 0 until items.length()) {
                    if (ctl.cancel) throw TaskFail("cancelled")
                    arr.put(sha256(items.get(i).toString()))
                }
                out.put("value", arr)
            }
            "word_count" -> {
                if (p.has("items")) {
                    val items = p.getJSONArray("items")
                    var total = 0L
                    for (i in 0 until items.length()) {
                        if (ctl.cancel) throw TaskFail("cancelled")
                        total += countWords(items.get(i).toString())
                    }
                    out.put("value", total)
                } else {
                    out.put("words", countWords(p.optString("text")))
                }
            }
            "echo" -> out.put("echo", p.opt("data"))
            "sleep" -> {
                val end = System.currentTimeMillis() + p.optLong("ms", 1000L)
                while (System.currentTimeMillis() < end) {
                    if (ctl.cancel) throw TaskFail("cancelled")
                    Thread.sleep(100)
                }
                out.put("slept", p.optLong("ms", 1000L))
            }
            "js", "js_map", "js_range" -> {
                if (!allowJs) throw TaskFail("this phone does not allow JavaScript tasks", fatal = false)
                out.put("value", runJs(ctx, type, p, ctl))
            }
            else -> throw TaskFail("unknown task type: $type")
        }
        return out
    }

    private fun sha256(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun countWords(s: String): Int =
        s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.size

    // ---------- number work, spread over all cores ----------

    private fun parallel(a: Long, b: Long, ctl: Ctl, work: (Long, Long, Ctl) -> Long): Long {
        val n = b - a
        if (n <= 0L) return 0L
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val parts = if (n < 100_000L) 1 else cores
        if (parts == 1) return work(a, b, ctl)
        val base = n / parts
        val rem = n % parts
        val res = LongArray(parts)
        val errs = arrayOfNulls<Throwable>(parts)
        val threads = ArrayList<Thread>()
        for (i in 0 until parts) {
            val lo = a + base * i + minOf(i.toLong(), rem)
            val hi = lo + base + (if (i < rem) 1L else 0L)
            val idx = i
            val t = Thread {
                try {
                    res[idx] = work(lo, hi, ctl)
                } catch (e: Throwable) {
                    errs[idx] = e
                }
            }
            t.start()
            threads.add(t)
        }
        for (t in threads) t.join()
        for (e in errs) if (e != null) throw e
        var total = 0L
        for (r in res) total += r
        return total
    }

    private fun sumRange(lo: Long, hi: Long, ctl: Ctl): Long {
        var s = 0L
        var i = lo
        while (i < hi) {
            val end = minOf(hi, i + 4_000_000L)
            while (i < end) {
                s += i
                i++
            }
            if (ctl.cancel) throw TaskFail("cancelled")
        }
        return s
    }

    private fun countPrimes(lo: Long, hi: Long, ctl: Ctl): Long {
        var n = 0L
        var x = maxOf(lo, 2L)
        var k = 0
        while (x < hi) {
            if (isPrime(x)) n++
            x++
            k++
            if (k == 20000) {
                k = 0
                if (ctl.cancel) throw TaskFail("cancelled")
            }
        }
        return n
    }

    private fun isPrime(n: Long): Boolean {
        if (n < 2) return false
        if (n % 2 == 0L) return n == 2L
        var i = 3L
        while (i * i <= n) {
            if (n % i == 0L) return false
            i += 2
        }
        return true
    }

    // ---------- JavaScript ----------

    private fun lit(v: Any?): String =
        if (v == null || v == JSONObject.NULL) "null"
        else if (v is String) JSONObject.quote(v)
        else v.toString()

    private fun runJs(ctx: Context, type: String, p: JSONObject, ctl: Ctl): Any? {
        val code = p.optString("code")
        if (code.isEmpty()) throw TaskFail("missing code")
        val call = when (type) {
            "js" ->
                "var __v=__fn(" + lit(p.opt("input")) + ");" +
                    "return JSON.stringify({ok:true,v:(__v===undefined?null:__v)});"
            "js_map" -> {
                val items = p.getJSONArray("items")
                val start = p.optLong("start", 0L)
                "var __it=" + items.toString() + ";var __o=[];" +
                    "for(var __i=0;__i<__it.length;__i++){var __r=__fn(__it[__i]," + start + "+__i);" +
                    "__o.push(__r===undefined?null:__r);}" +
                    "return JSON.stringify({ok:true,v:__o});"
            }
            else ->
                "var __v=__fn(" + p.getLong("a") + "," + p.getLong("b") + ");" +
                    "return JSON.stringify({ok:true,v:(__v===undefined?null:__v)});"
        }
        val body = code + "\n;return (typeof run==='function')?run:null;"
        val script = "(function(){try{" +
            "var __fn=(new Function(" + JSONObject.quote(body) + "))();" +
            "if(!__fn)return JSON.stringify({ok:false,error:'define a function called run'});" +
            call +
            "}catch(e){return JSON.stringify({ok:false,error:String(e)});}})()"
        val timeoutMs = p.optLong("timeout_s", 120L).coerceAtLeast(1L) * 1000L
        val raw = engine(ctx).eval(script, timeoutMs, ctl)
        val s = JSONTokener(raw).nextValue() as? String
            ?: throw TaskFail("JavaScript returned nothing")
        val r = try {
            JSONObject(s)
        } catch (e: Exception) {
            throw TaskFail("bad JavaScript result")
        }
        if (!r.optBoolean("ok")) throw TaskFail("JavaScript error: " + r.optString("error"))
        return r.opt("v")
    }
}
