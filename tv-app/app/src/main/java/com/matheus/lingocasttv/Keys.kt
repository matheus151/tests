package com.matheus.lingocasttv

import android.content.Context
import java.util.Properties

/**
 * Chaves de API. Elas NÃO ficam no GitHub: o arquivo assets/keys.properties é
 * colocado dentro do APK só na cópia instalada por link. Na primeira abertura
 * elas são guardadas no próprio app, então as atualizações automáticas
 * (APK do GitHub, sem chaves) continuam funcionando.
 */
object Keys {
    var youtube = ""; private set
    var groq = ""; private set
    var supadata = ""; private set

    fun load(ctx: Context) {
        Store.init(ctx)
        val p = Properties()
        try {
            ctx.assets.open("keys.properties").use { p.load(it) }
        } catch (_: Exception) { }
        val yt = p.getProperty("youtube", "").trim()
        val gq = p.getProperty("groq", "").trim()
        val sp = p.getProperty("supadata", "").trim()
        if (yt.isNotEmpty() || gq.isNotEmpty()) Store.saveKeys(yt, gq, sp)
        youtube = yt.ifEmpty { Store.keyYt() }
        groq = gq.ifEmpty { Store.keyGroq() }
        supadata = sp.ifEmpty { Store.keySupa() }
    }
}
