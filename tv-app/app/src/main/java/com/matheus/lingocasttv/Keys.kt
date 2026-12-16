package com.matheus.lingocasttv

import android.content.Context
import java.util.Properties

/**
 * Chaves de API. Elas NÃO ficam no GitHub: o arquivo assets/keys.properties é
 * colocado dentro do APK depois do build, só na cópia que vai para a TV.
 */
object Keys {
    var youtube = ""; private set
    var groq = ""; private set
    var supadata = ""; private set

    fun load(ctx: Context) {
        val p = Properties()
        try {
            ctx.assets.open("keys.properties").use { p.load(it) }
        } catch (_: Exception) { }
        youtube = p.getProperty("youtube", "").trim()
        groq = p.getProperty("groq", "").trim()
        supadata = p.getProperty("supadata", "").trim()
    }
}
