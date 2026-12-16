package com.matheus.lingocasttv

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Traduz a legenda inteira em lotes, começando pela fala que está na tela.
 * Google Tradutor (sem chave) primeiro; se ele bloquear, usa o Groq.
 * Fica tudo em cache por vídeo: reabrir o vídeo já vem traduzido.
 */
class Translator(ctx: Context, cacheKey: String, private val onReady: () -> Unit) {
    private val map = ConcurrentHashMap<String, String>()
    private val file = File(File(ctx.filesDir, "trad").apply { mkdirs() },
        cacheKey.replace(Regex("[^A-Za-z0-9_.-]"), "_").takeLast(120) + ".json")
    private var cues: List<Cue> = emptyList()
    @Volatile private var focus = 0
    private var job: Job? = null
    @Volatile var lastError = ""; private set
    @Volatile private var dirty = false

    init {
        try {
            if (file.exists()) {
                val o = JSONObject(file.readText())
                o.keys().forEach { k -> map[k] = o.getString(k) }
            }
        } catch (_: Exception) { }
    }

    fun get(text: String): String? = map[text]

    fun setCues(list: List<Cue>) { cues = list }

    fun focusOn(index: Int) { if (index >= 0) focus = index }

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { loop() }
    }

    fun stop() { job?.cancel(); save() }

    private fun save() {
        if (!dirty) return
        dirty = false
        try {
            val o = JSONObject()
            map.forEach { (k, v) -> o.put(k, v) }
            file.writeText(o.toString())
        } catch (_: Exception) { }
    }

    private suspend fun loop() {
        var fails = 0
        var useGroq = false
        var sinceSave = 0
        while (kotlin.coroutines.coroutineContext.isActive) {
            val list = cues
            if (list.isEmpty()) { delay(500); continue }
            val batch = nextBatch(list)
            if (batch.isEmpty()) { save(); delay(1500); continue }
            val texts = batch.map { it.text }
            val result: List<String>? = try {
                if (useGroq) groq(texts) else google(texts)
            } catch (e: Exception) {
                lastError = e.message ?: "erro"
                null
            }
            if (result != null && result.size == texts.size) {
                texts.forEachIndexed { i, t -> if (result[i].isNotBlank()) map[t] = result[i].trim() }
                dirty = true
                fails = 0
                withContext(Dispatchers.Main) { onReady() }
                if (++sinceSave >= 5) { save(); sinceSave = 0 }
                delay(250)
            } else {
                fails++
                if (!useGroq && fails >= 2 && Keys.groq.isNotEmpty()) { useGroq = true; fails = 0 }
                else if (useGroq && fails >= 2) { useGroq = false; fails = 0; delay(15000) }
                else delay(1500)
            }
        }
    }

    /** Lote contíguo de falas sem tradução, a partir da que está na tela. */
    private fun nextBatch(list: List<Cue>): List<Cue> {
        val n = list.size
        val f = focus.coerceIn(0, n - 1)
        var startIdx = -1
        for (k in 0 until n) {
            val i = (f + k) % n
            if (!map.containsKey(list[i].text)) { startIdx = i; break }
        }
        if (startIdx < 0) return emptyList()
        val out = ArrayList<Cue>()
        var chars = 0
        var i = startIdx
        val seen = HashSet<String>()
        while (i < n && out.size < 30) {
            val t = list[i].text
            if (!map.containsKey(t) && seen.add(t)) {
                if (chars + t.length > 1400 && out.isNotEmpty()) break
                out.add(list[i]); chars += t.length + 1
            }
            i++
        }
        return out
    }

    // ---------- Google Tradutor (sem chave) ----------
    private fun googleOne(q: String): String {
        val u = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=pt&dt=t&q=" + Net.enc(q)
        val d = JSONArray(Net.get(u, timeoutMs = 10000))
        val segs = d.getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until segs.length()) {
            val s = segs.optJSONArray(i) ?: continue
            if (!s.isNull(0)) sb.append(s.getString(0))
        }
        return sb.toString()
    }

    private fun google(texts: List<String>): List<String> {
        val joined = texts.joinToString("\n")
        val parts = googleOne(joined).split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size == texts.size) return parts
        // O Google juntou/separou linhas: traduz uma a uma este lote
        return texts.map { googleOne(it).trim() }
    }

    // ---------- Groq (reserva) ----------
    private fun groq(texts: List<String>): List<String> {
        val model = Groq.chatModel() ?: throw Exception("Groq sem modelo disponível")
        val input = JSONArray(); texts.forEach { input.put(it) }
        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("response_format", JSONObject().put("type", "json_object"))
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content",
                    "Você traduz legendas de inglês para português brasileiro natural, para quem estuda inglês. " +
                    "Recebe um JSON {\"linhas\": [...]} e responde SOMENTE {\"t\": [...]} com a mesma quantidade de itens, na mesma ordem."))
                .put(JSONObject().put("role", "user").put("content", JSONObject().put("linhas", input).toString())))
        val r = JSONObject(Net.post("https://api.groq.com/openai/v1/chat/completions", body.toString(),
            "application/json", mapOf("Authorization" to "Bearer ${Keys.groq}"), 30000))
        val content = r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        val m = Regex("\\{[\\s\\S]*\\}").find(content)?.value ?: content
        val arr = JSONObject(m).getJSONArray("t")
        return (0 until arr.length()).map { arr.optString(it) }
    }
}

object Groq {
    @Volatile private var cached: String? = null

    /** Pergunta à conta quais modelos existem (os nomes mudam com o tempo). */
    fun chatModel(): String? {
        cached?.let { return it }
        val prefer = listOf("llama-3.3-70b-versatile", "openai/gpt-oss-120b", "openai/gpt-oss-20b",
            "meta-llama/llama-4-scout-17b-16e-instruct", "llama-3.1-8b-instant")
        val ids = try {
            val a = JSONObject(Net.get("https://api.groq.com/openai/v1/models",
                mapOf("Authorization" to "Bearer ${Keys.groq}"))).getJSONArray("data")
            (0 until a.length()).map { a.getJSONObject(it).optString("id") }
        } catch (_: Exception) { emptyList() }
        val pick = prefer.firstOrNull { it in ids }
            ?: ids.firstOrNull { !it.contains("whisper") && !it.contains("guard") && !it.contains("tts") && !it.contains("orpheus") }
            ?: prefer.first()
        cached = pick
        return pick
    }
}
