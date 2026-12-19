package com.matheus.lingocasttv

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Atualização dentro do app: confere a versão publicada no GitHub
 * (release "tv-latest" do repositório) e instala o APK novo.
 * As chaves ficam guardadas no app, então o APK do GitHub não precisa delas.
 */
object Updater {
    private const val API = "https://api.github.com/repos/matheus151/tests/releases/tags/tv-latest"

    class Info(val versionCode: Int, val url: String)

    fun currentVersion(ctx: Context): Int = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
    } catch (_: Exception) { 0 }

    /** Devolve a versão nova, ou null se já está atualizado. Rodar fora da thread principal. */
    fun check(ctx: Context): Info? {
        val j = JSONObject(Net.get(API, mapOf("Accept" to "application/vnd.github+json"), 10000))
        val body = j.optString("body") + " " + j.optString("name")
        val code = Regex("versionCode=(\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("build (\\d+)").find(body)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val assets = j.optJSONArray("assets") ?: return null
        var url = ""
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); break }
        }
        if (url.isEmpty() || code <= currentVersion(ctx)) return null
        return Info(code, url)
    }

    /** Baixa o APK para o cache do app. progress(0..100). */
    fun download(ctx: Context, url: String, progress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "LingoCastTV.apk")
        var u = url
        var c: HttpURLConnection
        var hops = 0
        while (true) {      // segue os redirecionamentos do GitHub
            c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000; c.readTimeout = 30000
            val code = c.responseCode
            if (code in 300..399 && hops++ < 6) { u = c.getHeaderField("Location"); c.disconnect(); continue }
            if (code !in 200..299) { c.disconnect(); throw Exception("Download falhou ($code)") }
            break
        }
        val total = c.contentLengthLong
        c.inputStream.use { inp ->
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                var done = 0L; var last = -1
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    o.write(buf, 0, n); done += n
                    if (total > 0) { val pc = (done * 100 / total).toInt(); if (pc != last) { last = pc; progress(pc) } }
                }
            }
        }
        c.disconnect()
        return out
    }

    /** true se já pode instalar; false se abriu a tela de permissão. */
    fun ensurePermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()) return true
        return try {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            false
        } catch (_: Exception) { true }   // TV sem essa tela: o instalador pergunta sozinho
    }

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", apk)
        @Suppress("DEPRECATION")
        val i = Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(i) }
        catch (_: Exception) {
            ctx.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
