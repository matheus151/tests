package com.matheus.lingocasttv

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Item mostrado nas grades da tela inicial. */
data class Item(
    val kind: Kind,
    val id: String,              // id do vídeo/canal do YouTube ou caminho do arquivo
    val title: String,
    val sub: String = "",
    val thumb: String = "",
    val duration: String = "",
    val progress: Float = -1f    // 0..1 = quanto já foi assistido
) {
    enum class Kind { VIDEO, CHANNEL, FILE }
}

enum class TradMode(val label: String) { VISIVEL("Visível"), BORRADA("Borrada"), DESLIGADA("Desligada") }

object Store {
    private lateinit var p: SharedPreferences

    fun init(ctx: Context) {
        if (!::p.isInitialized) p = ctx.getSharedPreferences("lingocast", Context.MODE_PRIVATE)
    }

    // ---------- ajustes do player ----------
    var tradMode: TradMode
        get() = TradMode.values().getOrElse(p.getInt("trad_mode", 1)) { TradMode.BORRADA }
        set(v) = p.edit().putInt("trad_mode", v.ordinal).apply()

    /** 1 = leve, 2 = médio, 3 = forte, 4 = muito forte */
    var blurLevel: Int
        get() = p.getInt("blur", 2)
        set(v) = p.edit().putInt("blur", v).apply()

    var fontScale: Float
        get() = p.getFloat("font", 1f)
        set(v) = p.edit().putFloat("font", v).apply()

    var speed: Float
        get() = p.getFloat("speed", 1f)
        set(v) = p.edit().putFloat("speed", v).apply()

    /** Modo usado quando a tradução "sempre visível" é desligada no ↓ */
    var hiddenMode: TradMode
        get() = TradMode.values().getOrElse(p.getInt("hidden_mode", 1)) { TradMode.BORRADA }
        set(v) = p.edit().putInt("hidden_mode", v.ordinal).apply()

    var hintCount: Int
        get() = p.getInt("hint_count", 0)
        set(v) = p.edit().putInt("hint_count", v).apply()

    /** Pausa sozinho no fim de cada fala */
    var autoPause: Boolean
        get() = p.getBoolean("auto_pause", false)
        set(v) = p.edit().putBoolean("auto_pause", v).apply()

    fun offsetFor(key: String): Float = p.getFloat("off_$key", 0f)
    fun setOffset(key: String, v: Float) = p.edit().putFloat("off_$key", v).apply()

    // ---------- histórico ("Continuar") ----------
    fun history(): List<JSONObject> {
        val a = try { JSONArray(p.getString("history", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }

    fun saveProgress(kind: String, id: String, title: String, thumb: String, sub: String, pos: Double, dur: Double) {
        if (id.isEmpty()) return
        val list = history().filterNot { it.optString("id") == id }.toMutableList()
        val o = JSONObject()
            .put("kind", kind).put("id", id).put("title", title).put("thumb", thumb)
            .put("sub", sub).put("pos", pos).put("dur", dur).put("ts", System.currentTimeMillis())
        list.add(0, o)
        val a = JSONArray()
        list.take(60).forEach { a.put(it) }
        p.edit().putString("history", a.toString()).apply()
    }

    fun positionOf(id: String): Double =
        history().firstOrNull { it.optString("id") == id }?.optDouble("pos", 0.0) ?: 0.0

    // ---------- canais favoritos ----------
    fun favChannels(): List<Item> {
        val a = try { JSONArray(p.getString("fav_channels", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            Item(Item.Kind.CHANNEL, it.optString("id"), it.optString("title"), "Canal favorito", it.optString("thumb"))
        }
    }

    fun isFav(channelId: String) = favChannels().any { it.id == channelId }

    fun toggleFav(ch: Item): Boolean {
        val list = favChannels().toMutableList()
        val had = list.removeAll { it.id == ch.id }
        if (!had) list.add(0, ch)
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("title", it.title).put("thumb", it.thumb)) }
        p.edit().putString("fav_channels", a.toString()).apply()
        return !had
    }

    // ---------- vídeos favoritos ----------
    fun favVideos(): List<Item> {
        val a = try { JSONArray(p.getString("fav_videos", "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
            Item(Item.Kind.VIDEO, it.optString("id"), it.optString("title"), it.optString("sub"), it.optString("thumb"))
        }
    }

    fun isFavVideo(id: String) = favVideos().any { it.id == id }

    fun toggleFavVideo(v: Item): Boolean {
        val list = favVideos().toMutableList()
        val had = list.removeAll { it.id == v.id }
        if (!had) list.add(0, v)
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("title", it.title).put("sub", it.sub).put("thumb", it.thumb)) }
        p.edit().putString("fav_videos", a.toString()).apply()
        return !had
    }

    fun lastFolder(): String = p.getString("last_folder", "") ?: ""
    fun setLastFolder(v: String) = p.edit().putString("last_folder", v).apply()
}
