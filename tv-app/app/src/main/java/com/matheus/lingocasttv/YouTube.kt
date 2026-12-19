package com.matheus.lingocasttv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class Page(val items: List<Item>, val next: String)

/** YouTube Data API v3 (busca, canais) + legendas (mesma cadeia do app do iPhone). */
object YouTube {
    private const val API = "https://www.googleapis.com/youtube/v3"
    private const val MIN_SECONDS = 90   // esconde Shorts e vídeos curtíssimos

    private fun apiGet(url: String): JSONObject {
        try {
            return JSONObject(Net.get(url))
        } catch (e: HttpError) {
            val msg = try {
                JSONObject(e.body).optJSONObject("error")?.optString("message") ?: ""
            } catch (_: Exception) { "" }
            throw Exception(if (msg.isNotEmpty()) msg else "YouTube respondeu ${e.code}")
        }
    }

    fun searchVideos(q: String, pageToken: String = "", channelId: String = ""): Page {
        if (Keys.youtube.isEmpty()) throw Exception("Chave do YouTube não configurada neste APK.")
        var u = "$API/search?part=snippet&type=video&maxResults=24&key=${Keys.youtube}"
        u += if (channelId.isNotEmpty()) "&channelId=${Net.enc(channelId)}&order=date"
             else "&q=${Net.enc(q)}&relevanceLanguage=en"
        if (pageToken.isNotEmpty()) u += "&pageToken=${Net.enc(pageToken)}"
        val d = apiGet(u)
        val arr = d.optJSONArray("items") ?: JSONArray()
        val ids = (0 until arr.length()).mapNotNull {
            arr.getJSONObject(it).optJSONObject("id")?.optString("videoId")?.takeIf { s -> s.isNotEmpty() }
        }
        val secs = HashMap<String, Int>()
        if (ids.isNotEmpty()) {
            try {
                val dd = apiGet("$API/videos?part=contentDetails&id=${ids.joinToString(",")}&key=${Keys.youtube}")
                val va = dd.optJSONArray("items") ?: JSONArray()
                for (i in 0 until va.length()) {
                    val v = va.getJSONObject(i)
                    secs[v.optString("id")] = isoSeconds(v.optJSONObject("contentDetails")?.optString("duration") ?: "")
                }
            } catch (_: Exception) { }
        }
        val items = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val vid = o.optJSONObject("id")?.optString("videoId") ?: continue
            if (vid.isEmpty()) continue
            val s = o.optJSONObject("snippet") ?: continue
            if (s.optString("liveBroadcastContent") == "live") continue
            val sec = secs[vid]
            if (sec != null && sec in 1 until MIN_SECONDS) continue
            val hist = Store.history().firstOrNull { it.optString("id") == vid }
            val prog = hist?.let {
                val dur = it.optDouble("dur", 0.0)
                if (dur > 0) (it.optDouble("pos", 0.0) / dur).toFloat() else -1f
            } ?: -1f
            items.add(
                Item(
                    Item.Kind.VIDEO, vid,
                    Subs.decodeEntities(s.optString("title")),
                    Subs.decodeEntities(s.optString("channelTitle")) + ago(s.optString("publishedAt")),
                    thumbOf(s),
                    if (sec != null && sec > 0) Subs.fmtTime(sec.toDouble()) else "",
                    prog
                )
            )
        }
        return Page(items, d.optString("nextPageToken", ""))
    }

    fun searchChannels(q: String, pageToken: String = ""): Page {
        if (Keys.youtube.isEmpty()) throw Exception("Chave do YouTube não configurada neste APK.")
        var u = "$API/search?part=snippet&type=channel&maxResults=24&q=${Net.enc(q)}&key=${Keys.youtube}"
        if (pageToken.isNotEmpty()) u += "&pageToken=${Net.enc(pageToken)}"
        val d = apiGet(u)
        val arr = d.optJSONArray("items") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull {
            val o = arr.getJSONObject(it)
            val cid = o.optJSONObject("id")?.optString("channelId") ?: return@mapNotNull null
            val s = o.optJSONObject("snippet") ?: return@mapNotNull null
            Item(Item.Kind.CHANNEL, cid, Subs.decodeEntities(s.optString("title")),
                Subs.decodeEntities(s.optString("description")).take(80), thumbOf(s))
        }
        return Page(items, d.optString("nextPageToken", ""))
    }

    class VideoInfo(val channelId: String, val channelTitle: String, val title: String)

    /** Canal e título de um vídeo (1 unidade de cota). */
    fun videoInfo(vid: String): VideoInfo? {
        if (Keys.youtube.isEmpty()) return null
        val d = apiGet("$API/videos?part=snippet&id=${Net.enc(vid)}&key=${Keys.youtube}")
        val s = d.optJSONArray("items")?.optJSONObject(0)?.optJSONObject("snippet") ?: return null
        return VideoInfo(s.optString("channelId"), Subs.decodeEntities(s.optString("channelTitle")),
            Subs.decodeEntities(s.optString("title")))
    }

    /** Foto do canal (para os favoritos). */
    fun channelThumb(cid: String): String = try {
        val d = apiGet("$API/channels?part=snippet&id=${Net.enc(cid)}&key=${Keys.youtube}")
        d.optJSONArray("items")?.optJSONObject(0)?.optJSONObject("snippet")?.let { thumbOf(it) } ?: ""
    } catch (_: Exception) { "" }

    /**
     * Vídeos recomendados para o fim do vídeo: a lista "a seguir" do próprio
     * YouTube (via servidores livres); se não vier, busca vídeos parecidos
     * pelo título e completa com outros do mesmo canal.
     */
    fun related(vid: String, title: String, channelId: String): List<Item> {
        val out = ArrayList<Item>()
        val seen = hashSetOf(vid)
        for (base in KNOWN_SERVERS) {
            try {
                val j = JSONObject(Net.get("$base/api/v1/videos/${Net.enc(vid)}?fields=recommendedVideos", timeoutMs = 9000))
                val arr = j.optJSONArray("recommendedVideos") ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val id = o.optString("videoId")
                    val len = o.optInt("lengthSeconds", 0)
                    if (id.isEmpty() || !seen.add(id) || (len in 1 until MIN_SECONDS)) continue
                    out.add(Item(Item.Kind.VIDEO, id, Subs.decodeEntities(o.optString("title")),
                        Subs.decodeEntities(o.optString("author")),
                        "https://i.ytimg.com/vi/$id/mqdefault.jpg",
                        if (len > 0) Subs.fmtTime(len.toDouble()) else ""))
                }
                if (out.size >= 6) return out.take(20)
            } catch (_: Exception) { }
        }
        // reserva: API oficial
        try {
            val q = title.replace(Regex("[^\\p{L}\\p{N} ]"), " ").split(' ').filter { it.length > 2 }.take(6).joinToString(" ")
            if (q.isNotBlank()) searchVideos(q).items.forEach { if (seen.add(it.id)) out.add(it) }
        } catch (_: Exception) { }
        if (out.size < 8 && channelId.isNotEmpty()) {
            try { searchVideos("", "", channelId).items.forEach { if (seen.add(it.id)) out.add(it) } } catch (_: Exception) { }
        }
        return out.take(24)
    }

    private fun thumbOf(s: JSONObject): String {
        val t = s.optJSONObject("thumbnails") ?: return ""
        return (t.optJSONObject("medium") ?: t.optJSONObject("high") ?: t.optJSONObject("default"))?.optString("url") ?: ""
    }

    private fun ago(iso: String): String {
        if (iso.length < 10) return ""
        return try {
            val y = iso.substring(0, 4).toInt(); val m = iso.substring(5, 7).toInt()
            val now = java.util.Calendar.getInstance()
            val months = (now.get(java.util.Calendar.YEAR) - y) * 12 + (now.get(java.util.Calendar.MONTH) + 1 - m)
            when {
                months <= 0 -> " • este mês"
                months < 12 -> " • há $months ${if (months == 1) "mês" else "meses"}"
                else -> " • há ${months / 12} ${if (months / 12 == 1) "ano" else "anos"}"
            }
        } catch (_: Exception) { "" }
    }

    fun isoSeconds(iso: String): Int {
        val m = Regex("""P(?:(\d+)D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?""").find(iso) ?: return 0
        val g = m.groupValues
        return (g[1].toIntOrNull() ?: 0) * 86400 + (g[2].toIntOrNull() ?: 0) * 3600 +
            (g[3].toIntOrNull() ?: 0) * 60 + (g[4].toIntOrNull() ?: 0)
    }

    // ===================== LEGENDAS =====================
    private val KNOWN_SERVERS = listOf(
        "https://yt.chocolatemoo53.com",
        "https://invidious.tiekoetter.com",
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
    )

    private fun cacheFile(ctx: Context, vid: String) = File(File(ctx.filesDir, "subs").apply { mkdirs() }, "yt_$vid.json")

    fun cachedCaptions(ctx: Context, vid: String): List<Cue>? {
        val f = cacheFile(ctx, vid)
        return if (f.exists()) try { Subs.fromJson(f.readText()) } catch (_: Exception) { null } else null
    }

    /**
     * Ordem: cache -> servidores livres (Invidious) -> Supadata (se tiver chave).
     * Devolve as falas já limpas e juntas em frases.
     */
    fun fetchCaptions(ctx: Context, vid: String, progress: (String) -> Unit): Pair<List<Cue>, String> {
        cachedCaptions(ctx, vid)?.let { if (it.isNotEmpty()) return it to "cache" }
        progress("Buscando legenda em inglês…")
        var found = tryServers(KNOWN_SERVERS, vid)
        if (found == null) {
            progress("Procurando outros servidores de legenda…")
            found = tryServers(serverList().filter { it !in KNOWN_SERVERS }, vid)
        }
        if (found == null && Keys.supadata.isNotEmpty()) {
            progress("Buscando legenda pela Supadata…")
            found = trySupadata(vid)
        }
        if (found == null) throw Exception("Nenhum servidor tinha a legenda em inglês deste vídeo.")
        val clean = Subs.toSentences(Subs.removeRolling(found.first))
        try { cacheFile(ctx, vid).writeText(Subs.toJson(clean)) } catch (_: Exception) { }
        return clean to found.second
    }

    private fun serverList(): List<String> = try {
        val arr = JSONArray(Net.get("https://api.invidious.io/instances.json?sort_by=type,users", timeoutMs = 10000))
        (0 until arr.length()).mapNotNull {
            val d = arr.optJSONArray(it)?.optJSONObject(1) ?: return@mapNotNull null
            val uri = d.optString("uri")
            if (uri.startsWith("https") && d.optString("type").startsWith("https") && d.opt("api") != false)
                uri.trimEnd('/') else null
        }.take(8)
    } catch (_: Exception) { emptyList() }

    private fun tryServers(servers: List<String>, vid: String): Pair<List<Cue>, String>? {
        for (base in servers) {
            try {
                val j = JSONObject(Net.get("$base/api/v1/captions/${Net.enc(vid)}", timeoutMs = 9000))
                val tracks = j.optJSONArray("captions") ?: continue
                if (tracks.length() == 0) continue
                val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }
                val en = list.filter { it.optString("languageCode").startsWith("en", true) }
                // Prefere legenda feita por gente; a automática fica de reserva
                val pick = en.firstOrNull { !it.optString("label").contains("auto", true) }
                    ?: en.firstOrNull() ?: list.first()
                val url = pick.optString("url")
                if (url.isEmpty()) continue
                val full = if (url.startsWith("http")) url else base + url
                val cues = Subs.parse(Net.get(full, timeoutMs = 15000))
                if (cues.size >= 3) return cues to base.removePrefix("https://")
            } catch (_: Exception) { }
        }
        return null
    }

    private fun trySupadata(vid: String): Pair<List<Cue>, String>? = try {
        val url = "https://api.supadata.ai/v1/transcript?url=" +
            Net.enc("https://www.youtube.com/watch?v=$vid") + "&lang=en"
        val d = JSONObject(Net.get(url, mapOf("x-api-key" to Keys.supadata), 25000))
        val c = d.optJSONArray("content") ?: JSONArray()
        val cues = (0 until c.length()).mapNotNull {
            val o = c.getJSONObject(it)
            val t = o.optString("text").replace('\n', ' ').trim()
            if (t.isEmpty()) null else {
                val s = o.optDouble("offset", 0.0) / 1000.0
                Cue(s, s + o.optDouble("duration", 2000.0) / 1000.0, Subs.decodeEntities(t))
            }
        }
        if (cues.size >= 3) cues to "Supadata" else null
    } catch (_: Exception) { null }

    fun extractId(s: String): String? {
        val t = s.trim()
        if (Regex("^[A-Za-z0-9_-]{11}$").matches(t)) return t
        val m = Regex("""(?:v=|youtu\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{11})""").find(t)
        return m?.groupValues?.get(1)
    }
}
