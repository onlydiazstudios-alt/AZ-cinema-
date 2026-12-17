package com.anotherzone.azcinema

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TransferServer(private val context: Context) : NanoHTTPD("0.0.0.0", 8765) {
    // Keep the companion pairing token stable across Activity/server restarts and app updates.
    // Otherwise an already-open phone tab keeps an obsolete token and every API request
    // (including Telegram previews) is rejected with HTTP 403.
    private val token: String = context.getSharedPreferences("az_cinema_pairing", Context.MODE_PRIVATE).let { prefs ->
        prefs.getString("pairing_token", null) ?: UUID.randomUUID().toString().also { generated ->
            prefs.edit().putString("pairing_token", generated).commit()
        }
    }
    private val telegram = TelegramManager.get(context)
    private val chatTitleCache = ConcurrentHashMap<Long, String>()
    @Volatile private var scanStatus = JSONObject().put("running", false).put("message", "Not checked yet").put("checked", 0).put("total", 0).put("found", 0)
    @Volatile private var scanResults = JSONArray()
    @Volatile private var scanThread: Thread? = null
    private fun root(): File = File(context.filesDir, "AZLibrary")
    private fun folder(category: String): File = File(root(), if (category == "TV Shows") "TV Shows" else "Movies").apply { mkdirs() }
    fun transferUrl(): String = "http://${MainActivity.localIp()}:8765/companion?token=$token"
    fun remoteToken(): String = token
    fun remoteCompanionUrl(): String =
        "https://az-cinema-remote.vercel.app/?token=" + java.net.URLEncoder.encode(token, "UTF-8")

    /** Dispatch a remote phone request on the TV. All media and Telegram work stays local. */
    fun remoteRpc(action: String, args: JSONObject): String {
        return when (action) {
            "telegram/status" -> telegram.statusJson()
            "telegram/chats" -> {
                val chats = JSONArray(telegram.chatsJson())
                for (i in 0 until chats.length()) {
                    val chat = chats.getJSONObject(i)
                    chatTitleCache[chat.optLong("id")] = chat.optString("title", "Telegram source")
                }
                chats.toString()
            }
            "sources" -> savedSources().toString()
            "sources/save" -> {
                val incoming = args.optJSONArray("ids") ?: JSONArray()
                val ids = JSONArray()
                val seen = HashSet<Long>()
                for (i in 0 until incoming.length()) {
                    val id = incoming.optLong(i)
                    if (id != 0L && seen.add(id) && ids.length() < 200) ids.put(id)
                }
                context.getSharedPreferences("az_cinema_sources", Context.MODE_PRIVATE)
                    .edit().putString("chat_ids", ids.toString()).commit()
                JSONObject().put("ok", true).put("count", ids.length()).toString()
            }
            "catalogue" -> catalogueJson(
                args.optInt("sourceIndex", 0).coerceAtLeast(0),
                args.optLong("fromMessageId", 0L).coerceAtLeast(0L)
            )
            "telegram/preview" -> {
                val chatId = args.optLong("chatId", 0L)
                require(chatId != 0L) { "Missing Telegram chat" }
                telegram.previewMessagesJson(chatId)
            }
            "telegram/messages" -> {
                val chatId = args.optLong("chatId", 0L)
                require(chatId != 0L) { "Missing Telegram chat" }
                telegram.messagesJson(chatId, args.optLong("fromMessageId", 0L))
            }
            "telegram/download" -> {
                val fileId = args.optInt("fileId", 0)
                val name = args.optString("name", "telegram-video.mp4")
                JSONObject().put("ok", true).put("status", telegram.enqueueDownload(fileId, name)).toString()
            }
            "scan/start" -> startMovieScan()
            "scan/status" -> movieScanStatus()
            "scan/results" -> movieScanResults()
            else -> throw IllegalArgumentException("Unsupported AZ CINEMA command")
        }
    }

    override fun serve(session: IHTTPSession): Response {
        val supplied = session.parameters["token"]?.firstOrNull()
        if (supplied != token) return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Pairing token missing or incorrect")
        return when {
            session.method == Method.GET && (session.uri == "/" || session.uri == "/index.html" || session.uri == "/companion") ->
                newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", companionPage())
            session.method == Method.GET && session.uri == "/telegram/status" -> json(telegram.statusJson())
            session.method == Method.GET && session.uri == "/telegram/chats" -> {
                val chats = JSONArray(telegram.chatsJson())
                for (i in 0 until chats.length()) {
                    val chat = chats.getJSONObject(i)
                    chatTitleCache[chat.optLong("id")] = chat.optString("title", "Telegram source")
                }
                json(chats.toString())
            }
            session.method == Method.GET && session.uri == "/scan/start" -> { startNewMovieScan(); json(scanStatus.toString()) }
            session.method == Method.GET && session.uri == "/scan/status" -> json(scanStatus.toString())
            session.method == Method.GET && session.uri == "/scan/results" -> json(scanResults.toString())
            session.method == Method.GET && session.uri == "/sources" -> json(savedSources().toString())
            session.method == Method.GET && session.uri == "/sources/save" -> {
                val ids = session.parameters["ids"]?.firstOrNull().orEmpty().split(",").mapNotNull { it.toLongOrNull() }.distinct().take(200)
                context.getSharedPreferences("az_cinema_sources", Context.MODE_PRIVATE).edit().putString("chat_ids", JSONArray(ids).toString()).apply()
                json(JSONObject().put("ok", true).put("count", ids.size).toString())
            }
            session.method == Method.GET && session.uri == "/catalogue" -> {
                if (!JSONObject(telegram.statusJson()).optBoolean("connected")) newFixedLengthResponse(Response.Status.CONFLICT, MIME_PLAINTEXT, "Connect Telegram first")
                else try {
                    val sourceIndex = session.parameters["source_index"]?.firstOrNull()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                    val fromMessageId = session.parameters["from_message_id"]?.firstOrNull()?.toLongOrNull() ?: 0L
                    json(catalogueJson(sourceIndex, fromMessageId))
                } catch (e: Exception) { newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "Catalogue error") }
            }
            session.method == Method.GET && session.uri == "/telegram/preview" -> {
                val chatId = session.parameters["chat_id"]?.firstOrNull()?.toLongOrNull() ?: 0L
                if (chatId == 0L) newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing chat_id")
                else try { json(telegram.previewMessagesJson(chatId)) } catch (e: Exception) { newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "Telegram preview error") }
            }
            session.method == Method.GET && session.uri == "/telegram/messages" -> {
                val chatId = session.parameters["chat_id"]?.firstOrNull()?.toLongOrNull() ?: 0L
                val fromId = session.parameters["from_message_id"]?.firstOrNull()?.toLongOrNull() ?: 0L
                if (chatId == 0L) newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing chat_id")
                else try { json(telegram.messagesJson(chatId, fromId)) } catch (e: Exception) { newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "Telegram error") }
            }
            session.method == Method.GET && session.uri == "/telegram/download" -> {
                val fileId = session.parameters["file_id"]?.firstOrNull()?.toIntOrNull() ?: 0
                val name = session.parameters["name"]?.firstOrNull() ?: "telegram-video.mp4"
                try { json(JSONObject().put("ok", true).put("status", telegram.enqueueDownload(fileId, name)).toString()) }
                catch (e: Exception) { newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, e.message ?: "Download could not start") }
            }
            session.method == Method.GET && session.uri == "/health" ->
                newFixedLengthResponse(Response.Status.OK, "application/json", JSONObject().put("ok", true).put("app", "AZ CINEMA").toString())
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
        }
    }

    private fun json(body: String): Response = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)

    private fun receive(session: IHTTPSession): Response {
        return try {
            val tempFiles = HashMap<String, String>()
            session.parseBody(tempFiles)
            val temp = tempFiles["file"] ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "No file received")
            val params = session.parameters
            val rawName = params["name"]?.firstOrNull() ?: "video"
            val cleanName = rawName.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifBlank { "video" }

            val tvMatch = Regex("(?i)^(.+?)[ ._-]+S(\\d{1,2})E(\\d{1,3})").find(cleanName)
            val destinationFolder = if (tvMatch != null) {
                val showName = tvMatch.groupValues[1].replace(Regex("[._]+"), " ").trim().take(70).ifBlank { "TV Show" }
                val seasonName = "Season " + tvMatch.groupValues[2].toInt()
                File(File(folder("TV Shows"), showName), seasonName).apply { mkdirs() }
            } else folder("Movies")
            val destination = File(destinationFolder, "${System.currentTimeMillis()}_$cleanName")
            FileInputStream(temp).use { input -> FileOutputStream(destination).use { output -> input.copyTo(output) } }
            newFixedLengthResponse(Response.Status.OK, "application/json",
                JSONObject().put("ok", true).put("name", cleanName).put("folder", destinationFolder.name).put("bytes", destination.length()).toString())
        } catch (e: Exception) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Upload failed: ${e.message}")
        }
    }

    fun startMovieScan(): String { startNewMovieScan(); return scanStatus.toString() }
    fun movieScanStatus(): String = scanStatus.toString()
    fun movieScanResults(): String = scanResults.toString()

    private fun startNewMovieScan() {
        synchronized(this) {
            if (scanThread?.isAlive == true) return
            val sources = savedSources()
            scanResults = JSONArray()
            scanStatus = JSONObject().put("running", true).put("message", "Preparing scan").put("checked", 0).put("total", sources.length()).put("found", 0)
            scanThread = Thread({
                val prefs = context.getSharedPreferences("az_cinema_scan", Context.MODE_PRIVATE)
                var found = 0
                try {
                    val chats = JSONArray(telegram.chatsJson())
                    for (i in 0 until chats.length()) { val chat = chats.getJSONObject(i); chatTitleCache[chat.optLong("id")] = chat.optString("title", "Telegram source") }
                    for (i in 0 until sources.length()) {
                        val chatId = sources.optLong(i); val title = chatTitleCache[chatId] ?: "Telegram source"
                        scanStatus = JSONObject().put("running", true).put("message", "Checking " + title).put("checked", i).put("total", sources.length()).put("found", found)
                        val lastSeen = prefs.getLong("last_seen_" + chatId, 0L)
                        var fromId = 0L; var newestSeen = lastSeen; var pages = 0; var keepGoing = true
                        while (keepGoing && pages < 50) {
                            val page = JSONObject(telegram.messagesJson(chatId, fromId)); val media = page.optJSONArray("items") ?: JSONArray()
                            for (j in 0 until media.length()) { val item = media.getJSONObject(j); val mid = item.optLong("messageId"); if (mid > newestSeen) newestSeen = mid; if (lastSeen == 0L || mid > lastSeen) { item.put("chatId", chatId).put("source", title); scanResults.put(item); found++ } }
                            val next = page.optLong("nextFromMessageId")
                            keepGoing = page.optBoolean("hasMore") && next > 0L && next != fromId && (lastSeen == 0L || next > lastSeen); fromId = next; pages++
                            scanStatus = JSONObject().put("running", true).put("message", "Checking " + title + " (" + (pages * 100) + " messages)").put("checked", i + 1).put("total", sources.length()).put("found", found)
                        }
                        if (newestSeen > lastSeen) prefs.edit().putLong("last_seen_" + chatId, newestSeen).apply()
                    }
                    scanStatus = JSONObject().put("running", false).put("message", if (found == 0) "No new videos found" else "Scan complete").put("checked", sources.length()).put("total", sources.length()).put("found", found)
                } catch (e: Exception) { scanStatus = JSONObject().put("running", false).put("message", "Scan stopped: " + (e.message ?: "Telegram error")).put("checked", scanStatus.optInt("checked")).put("total", sources.length()).put("found", found).put("error", e.message ?: "Telegram error") }
            }, "AZ-Cinema-New-Movie-Scan").apply { isDaemon = true; start() }
        }
    }
    private fun savedSources(): JSONArray {
        val raw = context.getSharedPreferences("az_cinema_sources", Context.MODE_PRIVATE).getString("chat_ids", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    private fun catalogueJson(sourceIndex: Int = 0, fromMessageId: Long = 0L): String {
        val saved = savedSources()
        if (sourceIndex >= saved.length()) {
            return JSONObject().put("items", JSONArray()).put("sourceCount", saved.length())
                .put("nextSourceIndex", saved.length()).put("nextFromMessageId", 0L).put("hasMore", false).toString()
        }
        val chatId = saved.optLong(sourceIndex)
        if (chatId == 0L) {
            return JSONObject().put("items", JSONArray()).put("sourceCount", saved.length())
                .put("nextSourceIndex", sourceIndex + 1).put("nextFromMessageId", 0L)
                .put("hasMore", sourceIndex + 1 < saved.length()).toString()
        }
        val page = JSONObject(telegram.messagesJson(chatId, fromMessageId))
        val items = page.optJSONArray("items") ?: JSONArray()
        val hasMoreInSource = page.optBoolean("hasMore")
        val nextSourceIndex = if (hasMoreInSource) sourceIndex else sourceIndex + 1
        val nextFrom = if (hasMoreInSource) page.optLong("nextFromMessageId") else 0L
        val title = chatTitleCache[chatId] ?: "Telegram source"
        for (i in 0 until items.length()) {
            items.getJSONObject(i).put("chatId", chatId).put("source", title)
        }
        return JSONObject().put("items", items).put("sourceCount", saved.length())
            .put("nextSourceIndex", nextSourceIndex).put("nextFromMessageId", nextFrom)
            .put("hasMore", nextSourceIndex < saved.length() || hasMoreInSource).toString()
    }

    private fun companionPage(): String = """
<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"><meta name="theme-color" content="#08090d"><title>AZ CINEMA</title>
<style>
:root{color-scheme:dark;--muted:#a5aaba;--line:#2a2e3a}*{box-sizing:border-box}body{margin:0;background:radial-gradient(ellipse at 80% -10%,#382252,transparent 40%),#08090d;color:#f8f7fb;font:15px/1.45 -apple-system,BlinkMacSystemFont,Arial}header{position:sticky;top:0;padding:calc(16px + env(safe-area-inset-top)) 18px 14px;background:#090a0eee;backdrop-filter:blur(18px);border-bottom:1px solid #292d38;z-index:4}.brand{font-size:24px;font-weight:950;letter-spacing:2px}.brand span{color:#b88aff}.sub,.muted{color:var(--muted);font-size:12px}main{max-width:800px;margin:auto;padding:16px}.hero{padding:23px 18px;border-radius:18px;background:linear-gradient(115deg,#2a1b40,#172033);border:1px solid #4b3862;margin-bottom:16px}.hero h1{font-size:30px;line-height:1.05;margin:9px 0}.eyebrow{font-size:10px;letter-spacing:2px;color:#c8a6ff;font-weight:900}.panel{background:linear-gradient(145deg,#181c27,#10131b);border:1px solid var(--line);border-radius:16px;padding:16px;margin:14px 0}h2{font-size:18px;margin:0 0 8px}.tabs{display:flex;gap:8px;margin:14px 0}.tabs button{flex:1}.tab,button{border:0;border-radius:12px;padding:13px;background:linear-gradient(100deg,#8955d0,#5e72df);color:white;font-weight:850}.tab{background:#202431;border:1px solid #3c4150}.tab.active{background:#38244f;border-color:#a875e5}button{width:100%;margin-top:10px}button:disabled{opacity:.4}.row{display:flex;gap:10px;align-items:center;padding:12px 0;border-top:1px solid #2b303c}.row input{width:19px;height:19px;accent-color:#a970ff}.row strong{font-size:13px}.row small{display:block;color:#9da5b5;font-size:11px}.movie{display:flex;align-items:center;gap:12px;padding:12px 0;border-top:1px solid #2b303c}.poster{width:56px;height:70px;border-radius:8px;display:grid;place-items:center;background:linear-gradient(145deg,#4a2b63,#1c3151);color:#d8bcff;font-size:20px}.movie div:last-child{flex:1}.hidden{display:none}.empty{text-align:center;padding:20px 4px;color:#a5aaba;font-size:13px}
</style></head><body><header><div class="brand">AZ <span>CINEMA</span></div><div class="sub">ANOTHER ZONE · YOUR STREAMING LIBRARY</div></header><main>
<div class="hero"><div class="eyebrow">YOUR CINEMA, YOUR CONTROL</div><h1>Choose what lands<br>on your TV.</h1><p class="muted">Select Telegram sources, save your list, then browse a separate movie catalogue. Your phone never downloads or uploads movie files.</p><div id="connection" class="muted">Checking TV and Telegram connection…</div></div>
<div class="tabs"><button class="tab active" id="tabSources" onclick="tab('sources')">SOURCES</button><button class="tab" id="tabMovies" onclick="tab('movies')">MOVIE CATALOGUE</button></div>
<section id="sources" class="panel"><div class="eyebrow">01 · SOURCE MANAGER</div><h2>Find a Telegram source</h2><p class="muted">Search for a chat, channel or group. Open it to preview recent messages, then add it as an AZ CINEMA source.</p><input id="chatSearch" type="search" placeholder="Search chats, channels and bots…" oninput="renderSources()" style="width:100%"><div class="tabs" style="flex-wrap:wrap"><button class="tab active" id="filterAll" onclick="setChatFilter('All')">ALL</button><button class="tab" id="filterBot" onclick="setChatFilter('Bot')">BOTS</button><button class="tab" id="filterChannel" onclick="setChatFilter('Channel')">CHANNELS</button><button class="tab" id="filterGroup" onclick="setChatFilter('Group')">GROUPS</button><button class="tab" id="filterPrivate" onclick="setChatFilter('Private')">PRIVATE</button></div><div id="sourceList" class="empty">Loading Telegram…</div><div id="chatPreview" class="panel hidden"><h2 id="previewTitle">Chat preview</h2><div id="previewMessages"></div><button id="addSourceButton" onclick="addPreviewSource()">ADD AS AZ CINEMA SOURCE</button></div><h2>Selected sources</h2><div id="selectedSources" class="empty">No sources selected.</div><button onclick="saveSources()">SAVE MY SOURCES</button><p id="sourceNote" class="muted"></p></section>
<section id="movies" class="panel hidden"><div class="eyebrow">02 · DOWNLOAD CATALOGUE</div><h2>Available movies & episodes</h2><p class="muted">A separate catalogue built from your saved Telegram sources.</p><button class="tab" onclick="loadCatalogue(false)">REFRESH CATALOGUE</button><div id="movieList" class="empty">Save your sources first.</div><button id="loadMoreBtn" class="tab hidden" onclick="loadCatalogue(true)">LOAD MORE</button><button id="downloadBtn" onclick="downloadSelected()" disabled>DOWNLOAD SELECTED TO TV</button><p id="movieNote" class="muted"></p></section>
<section class="panel"><div class="eyebrow">03 · TV DOWNLOADS</div><h2>Download status</h2><div id="queue" class="muted">No downloads yet.</div></section></main>
<script>
const token=new URLSearchParams(location.search).get('token');let chats=[],saved=new Set(),items=[],selected=new Set(),catalogueSourceIndex=0,catalogueFromMessageId=0,catalogueHasMore=false,catalogueBusy=false,chatFilter='All';
async function api(p){let r=await fetch(p+(p.includes('?')?'&':'?')+'token='+encodeURIComponent(token));let t=await r.text();if(!r.ok)throw Error(t);return JSON.parse(t)}
function esc(s){return String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
function tab(v){for(let id of ['sources','movies'])document.getElementById(id).classList.toggle('hidden',id!==v);document.getElementById('tabSources').classList.toggle('active',v==='sources');document.getElementById('tabMovies').classList.toggle('active',v==='movies');if(v==='movies')loadCatalogue()}
async function init(){try{let s=await api('/telegram/status');document.getElementById('connection').textContent=s.connected?'● TV online · Telegram connected':'● TV online · '+s.state;if(!s.connected){document.getElementById('sourceList').textContent='Connect Telegram on the TV first.';return}chats=await api('/telegram/chats');saved=new Set((await api('/sources')).map(Number));renderSources();renderQueue(s.downloads||[])}catch(e){document.getElementById('connection').textContent='TV connection failed: '+e.message}}
function setChatFilter(value){
 chatFilter=value;
 for(const [kind,id] of [['All','filterAll'],['Bot','filterBot'],['Channel','filterChannel'],['Group','filterGroup'],['Private','filterPrivate']])document.getElementById(id).classList.toggle('active',kind===value);
 renderSources();
}
function renderSources(){
 const q=(document.getElementById('chatSearch')?.value||'').toLowerCase();
 const filtered=chats.filter(x=>(chatFilter==='All'||(x.kind||'Other')===chatFilter)&&String(x.title).toLowerCase().includes(q));
 const visible=filtered.slice(0,100);document.getElementById('sourceList').innerHTML=visible.map(x=>'<div class="row"><span style="flex:1"><strong>'+esc(x.title)+'</strong><small>'+esc(x.kind||x.type||'Telegram source')+'</small></span><button style="width:auto" onclick="previewChat('+Number(x.id)+')">PREVIEW</button></div>').join('')||'No matching Telegram chats. Try another filter or search term.';if(filtered.length>visible.length)document.getElementById('sourceList').insertAdjacentHTML('beforeend','<p class="muted">Showing 100 of '+filtered.length+' matches. Refine search to find a specific source.</p>');
 document.getElementById('selectedSources').innerHTML=[...saved].map(id=>{const x=chats.find(c=>Number(c.id)===Number(id));return x?'<div class="row"><strong>'+esc(x.title)+'</strong><button class="tab" style="width:auto" onclick="removeSource('+Number(id)+')">REMOVE</button></div>':''}).join('')||'No sources selected.';
}
let previewSourceId=0;
async function previewChat(id){
 previewSourceId=id;const chat=chats.find(x=>Number(x.id)===Number(id));if(!chat)return;
 document.getElementById('chatPreview').classList.remove('hidden');document.getElementById('previewTitle').textContent=chat.title;
 document.getElementById('previewMessages').textContent='Loading recent messages…';
 try{const r=await api('/telegram/preview?chat_id='+id);const rows=r.messages||[];document.getElementById('previewMessages').innerHTML=rows.map(m=>'<div class="row"><span><strong>'+(m.media?'▶ '+esc(m.fileName):'Message')+'</strong><small>'+esc(m.text||'Media or attachment')+'</small></span></div>').join('')||'No recent messages found.';document.getElementById('addSourceButton').textContent=saved.has(Number(id))?'SOURCE ALREADY ADDED':'ADD AS AZ CINEMA SOURCE';}
 catch(e){document.getElementById('previewMessages').textContent='Could not load preview: '+e.message;}
}
function addPreviewSource(){if(!previewSourceId)return;saved.add(Number(previewSourceId));renderSources();document.getElementById('addSourceButton').textContent='SOURCE ADDED';}
function removeSource(id){saved.delete(Number(id));renderSources();}
async function saveSources(){let ids=[...saved].map(String);try{let r=await api('/sources/save?ids='+encodeURIComponent(ids.join(',')));saved=new Set(ids.map(Number));document.getElementById('sourceNote').textContent='Saved '+r.count+' sources. Opening your catalogue…';tab('movies')}catch(e){document.getElementById('sourceNote').textContent=e.message}}
async function loadCatalogue(append=false){
 if(catalogueBusy)return;
 let box=document.getElementById('movieList');
 if(!append){items=[];catalogueSourceIndex=0;catalogueFromMessageId=0;catalogueHasMore=false;selected.clear();box.innerHTML='';}
 catalogueBusy=true;document.getElementById('loadMoreBtn').classList.add('hidden');document.getElementById('downloadBtn').disabled=true;
 if(!append)box.textContent='Building your catalogue…';
 try{
  let r=await api('/catalogue?source_index='+catalogueSourceIndex+'&from_message_id='+catalogueFromMessageId);
  const page=r.items||[];const offset=items.length;items=items.concat(page);
  catalogueSourceIndex=Number(r.nextSourceIndex||0);catalogueFromMessageId=Number(r.nextFromMessageId||0);catalogueHasMore=!!r.hasMore;
  if(items.length===0)box.innerHTML='<div class="empty">No video posts found in your saved sources yet.</div>';
  else if(page.length)box.insertAdjacentHTML('beforeend',page.map((x,i)=>'<label class="movie"><input type="checkbox" data-i="'+(offset+i)+'" onchange="toggleItem(this)"><span class="poster">▶</span><span><strong>'+esc(x.name)+'</strong><small class="muted">'+esc(x.source)+' · '+(Number(x.size)/1048576).toFixed(1)+' MB</small></span></label>').join(''));
  document.getElementById('loadMoreBtn').classList.toggle('hidden',!catalogueHasMore);
 }catch(e){box.textContent=e.message;}
 finally{catalogueBusy=false;}
}
function toggleItem(el){let i=Number(el.dataset.i);el.checked?selected.add(i):selected.delete(i);document.getElementById('downloadBtn').disabled=!selected.size}
async function downloadSelected(){const chosen=[...selected].map(i=>items[i]);document.getElementById('downloadBtn').disabled=true;document.getElementById('movieNote').textContent='Sending '+chosen.length+' selected item(s) to the TV…';const results=await Promise.allSettled(chosen.map(x=>api('/telegram/download?file_id='+x.fileId+'&name='+encodeURIComponent(x.name))));const n=results.filter(x=>x.status==='fulfilled').length;selected.clear();document.getElementById('movieNote').textContent=n+' item(s) queued on your TV.';refreshQueue()}
function renderQueue(a){document.getElementById('queue').innerHTML=a.length?a.map(x=>'<div class="row"><span><strong>'+esc(x.name)+'</strong><small>'+esc(x.status)+'</small></span></div>').join(''):'No downloads yet.'}
async function refreshQueue(){try{let s=await api('/telegram/status');renderQueue(s.downloads||[])}catch(e){}}
setInterval(refreshQueue,3000);init();
</script></body></html>
""".trimIndent()

}
