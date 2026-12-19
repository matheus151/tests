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

    // ---------- aparência da legenda ----------
    class Choice(val label: String, val color: Int)

    val SUB_COLORS = listOf(
        Choice("Branco", 0xFFFFFFFF.toInt()), Choice("Amarelo", 0xFFFFE14D.toInt()),
        Choice("Ciano", 0xFF7FE7FF.toInt()), Choice("Verde-claro", 0xFFA6F28C.toInt()),
        Choice("Laranja", 0xFFFFB25C.toInt()))
    val TR_COLORS = listOf(
        Choice("Amarelo suave", 0xFFFFD866.toInt()), Choice("Branco", 0xFFFFFFFF.toInt()),
        Choice("Cinza claro", 0xFFC9CED6.toInt()), Choice("Ciano", 0xFF7FE7FF.toInt()),
        Choice("Verde-claro", 0xFFA6F28C.toInt()))
    val BG_STYLES = listOf(
        Choice("Sombra suave (padrão)", 0x4D000000), Choice("Sem fundo (só contorno)", 0x00000000),
        Choice("Preto médio", 0x80000000.toInt()), Choice("Preto forte", 0xBF000000.toInt()),
        Choice("Azul-escuro suave", 0x66102040))

    var subColor: Int
        get() = p.getInt("sub_color", 0)
        set(v) = p.edit().putInt("sub_color", v).apply()
    var trColor: Int
        get() = p.getInt("tr_color", 0)
        set(v) = p.edit().putInt("tr_color", v).apply()
    var bgStyle: Int
        get() = p.getInt("bg_style", 0)
        set(v) = p.edit().putInt("bg_style", v).apply()
    /** Altura da caixa da legenda: 0 = padrão; cada nível sobe 14 dp; -1 = mais baixo */
    var subLift: Int
        get() = p.getInt("sub_lift", 0)
        set(v) = p.edit().putInt("sub_lift", v).apply()

    /** Qualidade do YouTube: 0 = automática, ou a altura (480, 720, 1080) */
    var ytQuality: Int
        get() = p.getInt("yt_quality", 1080)
        set(v) = p.edit().putInt("yt_quality", v).apply()

    /** 0 = justificado, 1 = centralizado */
    var align: Int
        get() = p.getInt("align", 0)
        set(v) = p.edit().putInt("align", v).apply()

    // ---------- chaves (sobrevivem às atualizações do app) ----------
    fun saveKeys(yt: String, groq: String, supa: String) =
        p.edit().putString("k_yt", yt).putString("k_groq", groq).putString("k_supa", supa).apply()
    fun keyYt() = p.getString("k_yt", "") ?: ""
    fun keyGroq() = p.getString("k_groq", "") ?: ""
    fun keySupa() = p.getString("k_supa", "") ?: ""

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
