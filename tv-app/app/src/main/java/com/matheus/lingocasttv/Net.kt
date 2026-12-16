package com.matheus.lingocasttv

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class HttpError(val code: Int, val body: String) : Exception("HTTP $code")

/** HTTP simples, sem bibliotecas: tudo roda fora da thread principal. */
object Net {
    private const val UA =
        "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun open(url: String, timeoutMs: Int): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        return c
    }

    private fun readAll(s: InputStream?): ByteArray {
        if (s == null) return ByteArray(0)
        s.use { return it.readBytes() }
    }

    private fun finish(c: HttpURLConnection): String {
        val code = c.responseCode
        val bytes = if (code in 200..299) readAll(c.inputStream) else readAll(c.errorStream)
        val text = String(bytes, Charsets.UTF_8)
        c.disconnect()
        if (code !in 200..299) throw HttpError(code, text)
        return text
    }

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 12000): String {
        val c = open(url, timeoutMs)
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        return finish(c)
    }

    fun getBytes(url: String, timeoutMs: Int = 12000): ByteArray {
        val c = open(url, timeoutMs)
        val code = c.responseCode
        if (code !in 200..299) { c.disconnect(); throw HttpError(code, "") }
        val b = readAll(c.inputStream)
        c.disconnect()
        return b
    }

    fun post(
        url: String, body: String, contentType: String,
        headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30000
    ): String {
        val c = open(url, timeoutMs)
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", contentType)
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return finish(c)
    }

    /** Envio multipart (arquivo de áudio para o Whisper). */
    fun postMultipart(
        url: String, fields: Map<String, String>, fileField: String, file: File,
        fileMime: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 180000
    ): String {
        val boundary = "----lingocast" + System.currentTimeMillis()
        val c = open(url, timeoutMs)
        c.requestMethod = "POST"
        c.doOutput = true
        c.setChunkedStreamingMode(64 * 1024)
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        c.outputStream.use { out ->
            val head = ByteArrayOutputStream()
            for ((k, v) in fields) {
                head.write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray())
            }
            head.write(
                ("--$boundary\r\nContent-Disposition: form-data; name=\"$fileField\"; filename=\"${file.name}\"\r\n" +
                    "Content-Type: $fileMime\r\n\r\n").toByteArray()
            )
            out.write(head.toByteArray())
            file.inputStream().use { it.copyTo(out, 64 * 1024) }
            out.write("\r\n--$boundary--\r\n".toByteArray())
        }
        return finish(c)
    }
}
