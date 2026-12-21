package com.phonecloud

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/** Small HTTP server, same endpoints as the Termux hub.py plus jobs, list and dashboard. */
class HubServer(
    private val store: Store,
    private val port: Int,
    private val token: String,
    private val filesDir: File
) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    @Volatile
    private var running = false

    private class Resp(val code: Int, val type: String, val body: ByteArray)

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        running = true
        filesDir.mkdirs()
        pool.execute {
            // housekeeping: lost workers, timeouts, old data
            while (running) {
                try {
                    Thread.sleep(3000)
                    store.maintenance()
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                }
            }
        }
        pool.execute {
            while (running) {
                try {
                    val c = s.accept()
                    pool.execute { handle(c) }
                } catch (e: Exception) {
                    if (running) Core.log("accept error: ${e.message}")
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (e: Exception) {
        }
        pool.shutdownNow()
    }

    // ---------- low level HTTP ----------

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        else -> "Error"
    }

    private fun write(sock: Socket, r: Resp) {
        val head = "HTTP/1.1 ${r.code} ${reason(r.code)}\r\n" +
            "Content-Type: ${r.type}\r\n" +
            "Content-Length: ${r.body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        val out = sock.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(r.body)
        out.flush()
    }

    private fun json(o: Any): Resp =
        Resp(200, "application/json", (o.toString() + "\n").toByteArray())

    private fun text(s: String, code: Int = 200): Resp =
        Resp(code, "text/plain; charset=utf-8", s.toByteArray())

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 20000
            val input = BufferedInputStream(sock.getInputStream())
            val reqLine = readLine(input) ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            val headers = HashMap<String, String>()
            while (true) {
                val l = readLine(input) ?: break
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }

            val len = headers["content-length"]?.toIntOrNull() ?: 0
            if (len < 0 || len > 50_000_000) {
                write(sock, text("too large", 413))
                return
            }
            val body = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = input.read(body, off, len - off)
                if (n < 0) break
                off += n
            }

            val qi = target.indexOf('?')
            val path = if (qi >= 0) target.substring(0, qi) else target
            val q = HashMap<String, String>()
            if (qi >= 0) {
                target.substring(qi + 1).split('&').forEach {
                    val kv = it.split('=', limit = 2)
                    if (kv[0].isNotEmpty()) {
                        q[URLDecoder.decode(kv[0], "UTF-8")] =
                            URLDecoder.decode(if (kv.size > 1) kv[1] else "", "UTF-8")
                    }
                }
            }

            val resp = try {
                route(method, path, q, headers, body)
            } catch (e: IllegalArgumentException) {
                text("bad request: ${e.message}", 400)
            } catch (e: org.json.JSONException) {
                text("bad request: ${e.message}", 400)
            } catch (e: Exception) {
                text("error: ${e.message}", 500)
            }
            write(sock, resp)
        } catch (e: Exception) {
            // client went away or timed out
        } finally {
            try {
                sock.close()
            } catch (e: Exception) {
            }
        }
    }

    // ---------- routing ----------

    private fun route(
        method: String,
        path: String,
        q: Map<String, String>,
        h: Map<String, String>,
        body: ByteArray
    ): Resp {
        if (path == "/ping") {
            val o = JSONObject()
            o.put("app", "phonecloud")
            o.put("version", "2.1")
            return json(o)
        }
        val tok = h["x-token"] ?: q["token"]
        if (tok != token) return text("unauthorized", 401)
        val seg = path.trim('/').split('/').map { URLDecoder.decode(it, "UTF-8") }

        return when (seg[0]) {
            "" -> Resp(200, "text/html; charset=utf-8", DASH.toByteArray())
            "status" -> {
                val o = JSONObject()
                o.put("counts", store.counts())
                o.put("workers", store.workersList())
                o.put("jobs", store.jobsList(15))
                o.put("tasks", store.listTasks(20))
                json(o)
            }
            "files" -> files(method, seg, body)
            "db" -> db(method, seg, body)
            "tasks" -> tasks(method, seg, body, h)
            "jobs" -> jobs(method, seg, body)
            "workers" -> workers(method, seg)
            "clear" -> {
                store.clearFinished()
                text("ok")
            }
            else -> text("not found", 404)
        }
    }

    private fun workerInfo(h: Map<String, String>): WorkerInfo {
        val name = (h["x-worker"] ?: "").ifEmpty { "anon" }
        val caps = (h["x-caps"] ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return WorkerInfo(
            name,
            h["x-speed"]?.toDoubleOrNull() ?: 0.0,
            h["x-cores"]?.toIntOrNull() ?: 1,
            h["x-ram-free"]?.toLongOrNull() ?: 512L,
            h["x-ram-total"]?.toLongOrNull() ?: 0L,
            h["x-battery"]?.toIntOrNull() ?: -1,
            h["x-charging"] != "0",
            caps,
            h["x-paused"] ?: ""
        )
    }

    private fun files(method: String, seg: List<String>, body: ByteArray): Resp {
        if (seg.size == 1 && method == "GET") {
            val arr = JSONArray()
            filesDir.list()?.sorted()?.forEach { arr.put(it) }
            return json(arr)
        }
        if (seg.size == 2) {
            val name = File(seg[1]).name
            if (name.isEmpty() || name == "." || name == "..") return text("bad name", 400)
            val f = File(filesDir, name)
            if (method == "GET") {
                return if (f.isFile) Resp(200, "application/octet-stream", f.readBytes())
                else text("not found", 404)
            }
            if (method == "POST" || method == "PUT") {
                f.writeBytes(body)
                Core.log("File saved: $name (${body.size} bytes)")
                return text("ok")
            }
        }
        return text("bad request", 400)
    }

    private fun db(method: String, seg: List<String>, body: ByteArray): Resp {
        if (seg.size != 2) return text("bad request", 400)
        if (method == "GET") {
            val v = store.kvGet(seg[1])
            return Resp(200, "application/json", ((v ?: "null") + "\n").toByteArray())
        }
        if (method == "PUT" || method == "POST") {
            store.kvPut(seg[1], String(body, Charsets.UTF_8))
            return text("ok")
        }
        return text("bad request", 400)
    }

    private fun tasks(method: String, seg: List<String>, body: ByteArray, h: Map<String, String>): Resp {
        if (seg.size == 1) {
            if (method == "POST") {
                val p = JSONObject(String(body, Charsets.UTF_8))
                val id = store.addTask(p)
                val o = JSONObject()
                o.put("id", id)
                return json(o)
            }
            if (method == "GET") return json(store.listTasks(100))
        }
        if (seg.size == 2 && seg[1] == "next" && method == "GET") {
            val w = workerInfo(h)
            return when (val r = store.nextTask(w)) {
                is Pull.Idle -> Resp(200, "application/json", "null\n".toByteArray())
                is Pull.Pause -> {
                    val o = JSONObject()
                    o.put("pause", true)
                    o.put("reason", r.reason)
                    o.put("retry_ms", 5000)
                    json(o)
                }
                is Pull.Work -> {
                    Core.log("Task ${r.id} -> ${w.name}")
                    val o = JSONObject()
                    o.put("id", r.id)
                    o.put("payload", JSONObject(r.payload))
                    json(o)
                }
            }
        }
        if (seg.size == 2 && method == "GET") {
            val o = store.taskInfo(seg[1])
            return if (o == null) text("not found", 404) else json(o)
        }
        if (seg.size == 3 && method == "POST") {
            val id = seg[1]
            when (seg[2]) {
                "result" -> {
                    val ms = h["x-elapsed"]?.toLongOrNull() ?: 0L
                    val r = JSONObject(String(body, Charsets.UTF_8))
                    val s = store.finishTask(id, r.toString(), h["x-worker"] ?: "", ms)
                    Core.log("Task $id: $s")
                    return text(s)
                }
                "fail" -> {
                    val r = JSONObject(String(body, Charsets.UTF_8))
                    val s = store.failTask(
                        id, h["x-worker"] ?: "", r.optString("error", "failed"),
                        r.optBoolean("oom"), r.optBoolean("fatal")
                    )
                    return text(s)
                }
                "heartbeat" -> {
                    val o = JSONObject()
                    if (store.heartbeat(id, workerInfo(h))) o.put("ok", true) else o.put("cancel", true)
                    return json(o)
                }
                "cancel" -> return text(if (store.cancelTask(id)) "ok" else "not cancellable", 200)
            }
        }
        return text("bad request", 400)
    }

    private fun jobs(method: String, seg: List<String>, body: ByteArray): Resp {
        if (seg.size == 1 && method == "POST") {
            val o = JSONObject(String(body, Charsets.UTF_8))
            val job = store.createJob(o)
            Core.log("Job $job created (${o.optString("type")})")
            val r = JSONObject()
            r.put("job", job)
            return json(r)
        }
        if (seg.size == 1 && method == "GET") return json(store.jobsList(50))
        if (seg.size == 2 && method == "GET") {
            val o = store.jobInfo(seg[1])
            return if (o == null) text("not found", 404) else json(o)
        }
        if (seg.size == 3 && seg[2] == "cancel" && method == "POST") {
            return text(if (store.cancelJob(seg[1])) "ok" else "not cancellable")
        }
        return text("bad request", 400)
    }

    private fun workers(method: String, seg: List<String>): Resp {
        if (seg.size == 1 && method == "GET") return json(store.workersList())
        if (seg.size == 3 && method == "POST") {
            when (seg[2]) {
                "pause" -> {
                    store.setWorkerPaused(seg[1], true)
                    return text("ok")
                }
                "resume" -> {
                    store.setWorkerPaused(seg[1], false)
                    return text("ok")
                }
            }
        }
        return text("bad request", 400)
    }

    companion object {
        private const val DASH = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Phone Cloud 2.1</title>
<style>
body{font-family:sans-serif;margin:12px;background:#f4f6f8;color:#222}
h1{font-size:20px;margin:0 0 6px}
.card{background:#fff;border-radius:8px;padding:10px;margin:8px 0;box-shadow:0 1px 3px #0002;overflow-x:auto}
table{width:100%;border-collapse:collapse;font-size:12px}
td,th{text-align:left;padding:4px;border-bottom:1px solid #eee;white-space:nowrap}
.bar{background:#e3e7ea;border-radius:4px;height:12px;min-width:90px}
.fill{background:#2e7d32;height:12px;border-radius:4px}
button{margin:2px;padding:6px 10px;font-size:13px}
select{padding:5px;font-size:13px;margin:2px}
textarea{width:100%;height:120px;font-family:monospace;font-size:12px;box-sizing:border-box}
pre{white-space:pre-wrap;word-break:break-all;font-size:12px;margin:6px 0 0 0}
</style></head><body>
<h1>Phone Cloud 2.1</h1>
<div class="card" id="c">Loading...</div>
<div class="card"><b>Workers</b><table id="w"></table></div>
<div class="card"><b>Jobs</b><table id="j"></table></div>
<div class="card" id="sendcard"><b>Send work</b><br>
Type: <select id="kind"><option value="jobs">Job (hub cuts it into pieces)</option><option value="tasks">Single task</option></select>
Run on: <select id="runon"><option value="">Any phone</option></select><br>
Examples: <button id="ex1">Sum job</button><button id="ex2">JavaScript job</button><button id="ex3">JavaScript task</button><button id="ex4">Sleep task</button><br>
<textarea id="body"></textarea><br>
<button id="send">Send</button><button id="clear">Clear finished</button>
<pre id="out"></pre></div>
<div class="card"><b>Recent tasks</b><table id="t"></table></div>
<script>
window.onerror=function(m){document.getElementById('c').textContent='Page error: '+m};
var tok=new URLSearchParams(location.search).get('token')||'';
function api(m,p,b){
  var u=p+(p.indexOf('?')>=0?'&':'?')+'token='+encodeURIComponent(tok);
  var o={method:m};if(b!=null)o.body=b;
  return fetch(u,o).then(function(r){return r.text()});
}
function el(t,txt,cls){var e=document.createElement(t);if(txt!=null)e.textContent=txt;if(cls)e.className=cls;return e}
function row(tb,cells,head){
  var tr=document.createElement('tr');
  cells.forEach(function(c){
    var td=document.createElement(head?'th':'td');
    if(c instanceof Node)td.appendChild(c);else td.textContent=(c==null?'':c);
    tr.appendChild(td);
  });
  tb.appendChild(tr);
}
function btn(label,fn){var b=el('button',label);b.onclick=fn;return b}
function show(t){var o=document.getElementById('out');try{o.textContent=JSON.stringify(JSON.parse(t),null,1)}catch(e){o.textContent=t}}
function bar(p){var b=el('div',null,'bar');var f=el('div',null,'fill');f.style.width=Math.max(0,Math.min(100,p))+'%';b.appendChild(f);return b}
function fillRunOn(workers){
  var sel=document.getElementById('runon');var cur=sel.value;
  sel.innerHTML='';
  var o0=el('option','Any phone');o0.value='';sel.appendChild(o0);
  workers.forEach(function(x){var o=el('option',x.name+(x.state==='offline'?' (offline)':''));o.value=x.name;sel.appendChild(o)});
  sel.value=cur;
}
function load(){
  api('GET','/status').then(function(t){
    var s=JSON.parse(t);
    document.getElementById('c').textContent='Pending '+s.counts.pending+'  |  Running '+s.counts.running+'  |  Done '+s.counts.done+'  |  Failed '+s.counts.failed;
    fillRunOn(s.workers);
    var w=document.getElementById('w');w.innerHTML='';
    row(w,['Worker','State','Speed','Cores','Free RAM','Battery','Task','Done','Seen','Actions'],1);
    s.workers.forEach(function(x){
      var bat=x.battery<0?'?':(x.battery+'%'+(x.charging?' +':''));
      var acts=document.createElement('span');
      if(x.paused){acts.appendChild(btn('Resume',function(){api('POST','/workers/'+encodeURIComponent(x.name)+'/resume','').then(load)}))}
      else{acts.appendChild(btn('Pause',function(){api('POST','/workers/'+encodeURIComponent(x.name)+'/pause','').then(load)}))}
      acts.appendChild(btn('Send work here',function(){
        document.getElementById('runon').value=x.name;
        document.getElementById('sendcard').scrollIntoView();
      }));
      row(w,[x.name,x.state,x.speed,x.cores,x.ram_free_mb+' MB',bat,x.current||'',x.done,x.seconds_ago+'s',acts]);
    });
    var j=document.getElementById('j');j.innerHTML='';
    row(j,['Job','Type','Status','Progress','Tasks','Time','Actions'],1);
    s.jobs.forEach(function(x){
      var tc=x.tasks;var tt=tc.done+'/'+(tc.done+tc.running+tc.pending+tc.failed);
      var acts=document.createElement('span');
      acts.appendChild(btn('Open',function(){api('GET','/jobs/'+x.job).then(show)}));
      if(x.status==='running')acts.appendChild(btn('Cancel',function(){api('POST','/jobs/'+x.job+'/cancel','').then(load)}));
      row(j,[x.job,x.type,x.status,bar(x.percent),x.percent+'%  ('+tt+')',x.seconds+'s',acts]);
    });
    var t2=document.getElementById('t');t2.innerHTML='';
    row(t2,['ID','Type','Status','Worker','Tries','Time','Result / error',''],1);
    s.tasks.forEach(function(x){
      var r=x.error?String(x.error):(x.result?JSON.stringify(x.result):'');
      if(r.length>90)r=r.substring(0,90)+'...';
      var a2=document.createElement('span');
      if(x.status==='pending'||x.status==='running')a2.appendChild(btn('Cancel',function(){api('POST','/tasks/'+x.id+'/cancel','').then(load)}));
      row(t2,[x.id,x.type,x.status,x.worker||'',x.attempts,x.ms?x.ms+' ms':'',r,a2]);
    });
  }).catch(function(e){document.getElementById('c').textContent='Cannot read status: '+e});
}
document.getElementById('ex1').onclick=function(){
  document.getElementById('kind').value='jobs';
  document.getElementById('body').value=JSON.stringify({type:'sum_range',a:0,b:3000000000},null,1);
};
document.getElementById('ex2').onclick=function(){
  var items=[];for(var i=1;i<=3000;i++)items.push(i);
  document.getElementById('kind').value='jobs';
  document.getElementById('body').value=JSON.stringify({type:'js_map',code:'function run(x){var s=0;for(var i=0;i<20000;i++){s+=Math.sqrt(x+i)}return Math.round(s)}',items:items});
};
document.getElementById('ex3').onclick=function(){
  document.getElementById('kind').value='tasks';
  document.getElementById('body').value=JSON.stringify({type:'js',code:'function run(x){return x*2}',input:21},null,1);
};
document.getElementById('ex4').onclick=function(){
  document.getElementById('kind').value='tasks';
  document.getElementById('body').value=JSON.stringify({type:'sleep',ms:5000},null,1);
};
document.getElementById('send').onclick=function(){
  var o;
  try{o=JSON.parse(document.getElementById('body').value)}catch(e){show('The box does not hold valid JSON: '+e);return}
  var only=document.getElementById('runon').value;
  if(only)o.only=only;
  api('POST','/'+document.getElementById('kind').value,JSON.stringify(o)).then(function(t){show(t);load()});
};
document.getElementById('clear').onclick=function(){api('POST','/clear','').then(load)};
load();setInterval(load,2000);
</script></body></html>"""
    }
}
