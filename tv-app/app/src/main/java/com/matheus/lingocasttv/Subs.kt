package com.matheus.lingocasttv

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class Cue(val start: Double, var end: Double, val text: String)

object Subs {

    /** Lê .srt/.vtt aceitando UTF-8 ou Windows-1252 (comum em legendas baixadas). */
    fun readTextFile(f: File): String {
        val bytes = f.readBytes()
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val s = try { dec.decode(ByteBuffer.wrap(bytes)).toString() }
        catch (_: CharacterCodingException) { String(bytes, Charset.forName("windows-1252")) }
        return s.removePrefix("﻿")
    }

    private val TIME = Regex(
        """(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[.,](\d{1,3})"""
    )
    private val TAGS = Regex("<[^>]*>|\\{[^}]*\\}")
    private val SPACES = Regex("\\s+")

    private fun sec(h: String?, m: String, s: String, ms: String): Double {
        val frac = ms.toInt() / when (ms.length) { 1 -> 10.0; 2 -> 100.0; else -> 1000.0 }
        return (h?.toIntOrNull() ?: 0) * 3600.0 + m.toInt() * 60.0 + s.toInt() + frac
    }

    fun decodeEntities(s: String): String = s
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
        .replace("&nbsp;", " ").replace(" ", " ")

    /** SRT ou WebVTT -> lista de falas. */
    fun parse(text: String): List<Cue> {
        val t = text.replace("\r\n", "\n").replace('\r', '\n')
        val lines = t.split('\n')
        val out = ArrayList<Cue>()
        var i = 0
        while (i < lines.size) {
            val m = TIME.find(lines[i])
            if (m == null) { i++; continue }
            val g = m.groupValues
            val st = sec(g[1].ifEmpty { null }, g[2], g[3], g[4])
            val en = sec(g[5].ifEmpty { null }, g[6], g[7], g[8])
            i++
            val sb = StringBuilder()
            while (i < lines.size && lines[i].isNotBlank()) {
                if (TIME.containsMatchIn(lines[i])) break
                sb.append(lines[i]).append(' ')
                i++
            }
            var txt = decodeEntities(sb.toString().replace(TAGS, " "))
            txt = txt.replace(SPACES, " ").trim()
            if (txt.isEmpty()) continue
            val prev = out.lastOrNull()
            if (prev != null && prev.text == txt) { prev.end = maxOf(prev.end, en); continue }
            out.add(Cue(st, maxOf(en, st + 0.4), txt))
        }
        out.sortBy { it.start }
        return out
    }

    /**
     * Legenda automática do YouTube vem "rolando": cada fala repete o fim da
     * anterior. Tira a repetição (mesma lógica do app do iPhone).
     */
    fun removeRolling(cues: List<Cue>): List<Cue> {
        val out = ArrayList<Cue>()
        var prevWords = emptyList<String>()
        for (c in cues) {
            val words = c.text.split(' ').filter { it.isNotBlank() }
            if (words.isEmpty()) continue
            var cut = 0
            for (k in minOf(prevWords.size, words.size) downTo 1) {
                var same = true
                for (j in 0 until k) {
                    if (!prevWords[prevWords.size - k + j].equals(words[j], ignoreCase = true)) { same = false; break }
                }
                if (same) { cut = k; break }
            }
            if (cut in 1..2 && cut != prevWords.size) cut = 0
            val fresh = words.drop(cut)
            prevWords = words
            if (fresh.isEmpty()) continue
            out.add(Cue(c.start, c.end, fresh.joinToString(" ")))
        }
        fixOverlaps(out)
        return out
    }

    fun fixOverlaps(list: MutableList<Cue>) {
        for (i in 0 until list.size - 1) {
            if (list[i].end > list[i + 1].start) list[i].end = list[i + 1].start
            if (list[i].end <= list[i].start) list[i].end = list[i].start + 0.4
        }
    }

    /**
     * Pedaços curtos (legenda automática) viram frases: assim as setas pulam de
     * frase em frase e a tradução sai com sentido. Legenda "normal" não muda.
     */
    fun toSentences(cues: List<Cue>): List<Cue> {
        if (cues.size < 8) return cues
        val avg = cues.sumOf { it.text.length } / cues.size
        if (avg >= 38) return cues
        val out = ArrayList<Cue>()
        var start = -1.0; var end = 0.0
        val sb = StringBuilder()
        fun flush() {
            if (sb.isNotEmpty()) out.add(Cue(start, end, sb.toString().trim()))
            sb.setLength(0); start = -1.0
        }
        for (c in cues) {
            if (start >= 0 && (c.start - end > 1.6)) flush()
            if (start < 0) start = c.start
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(c.text)
            end = c.end
            val endsSentence = c.text.trimEnd().lastOrNull()?.let { it == '.' || it == '?' || it == '!' } ?: false
            if (endsSentence && sb.length >= 25) flush()
            else if (sb.length >= 85 || end - start >= 6.5) flush()
        }
        flush()
        fixOverlaps(out)
        return out
    }

    /** Índice da fala ativa no tempo t (ou -1). Busca binária. */
    fun indexAt(cues: List<Cue>, t: Double): Int {
        var lo = 0; var hi = cues.size - 1; var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].start <= t) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }

    fun toJson(cues: List<Cue>): String {
        val a = JSONArray()
        cues.forEach { a.put(JSONObject().put("s", it.start).put("e", it.end).put("t", it.text)) }
        return a.toString()
    }

    fun fromJson(s: String): List<Cue> {
        val a = JSONArray(s)
        return (0 until a.length()).map {
            val o = a.getJSONObject(it)
            Cue(o.getDouble("s"), o.getDouble("e"), o.getString("t"))
        }
    }

    fun fmtTime(t: Double): String {
        val s = t.toInt().coerceAtLeast(0)
        val h = s / 3600; val m = (s % 3600) / 60; val ss = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, ss) else "%d:%02d".format(m, ss)
    }
}
