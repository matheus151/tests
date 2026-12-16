package com.matheus.lingocasttv

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext

/**
 * Gera legenda em inglês para vídeo do pendrive que não tem .srt:
 * decodifica o áudio aqui mesmo na TV (16 kHz, mono), manda em pedaços de
 * 10 minutos para o Whisper do Groq e devolve as falas aos poucos.
 * Começa pelo pedaço onde o vídeo está, para a legenda aparecer logo.
 */
class Whisper(private val ctx: Context, private val path: String, cacheKey: String) {
    companion object {
        const val CHUNK_SEC = 600L
        private const val RATE = 16000
    }

    private val cache = File(File(ctx.filesDir, "whisper").apply { mkdirs() },
        cacheKey.replace(Regex("[^A-Za-z0-9_.-]"), "_").takeLast(120) + ".json")
    private val done = HashMap<Int, List<Cue>>()
    private var codecUsed = false

    init {
        try {
            if (cache.exists()) {
                val o = JSONObject(cache.readText())
                o.keys().forEach { k -> done[k.toInt()] = Subs.fromJson(o.getJSONArray(k).toString()) }
            }
        } catch (_: Exception) { }
    }

    fun cachedCues(): List<Cue> = done.toSortedMap().values.flatten()

    private fun saveCache() {
        val o = JSONObject()
        done.forEach { (k, v) -> o.put(k.toString(), JSONArray(Subs.toJson(v))) }
        try { cache.writeText(o.toString()) } catch (_: Exception) { }
    }

    /**
     * Roda tudo (chamar em Dispatchers.IO). onProgress(texto); onCues(falas até agora).
     */
    suspend fun run(startAtSec: Double, onProgress: (String) -> Unit, onCues: (List<Cue>) -> Unit): Int {
        var made = 0
        if (Keys.groq.isEmpty()) throw Exception("Chave do Groq não configurada neste APK.")
        val ex = MediaExtractor()
        try {
            ex.setDataSource(path)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue
                val lang = if (f.containsKey(MediaFormat.KEY_LANGUAGE)) f.getString(MediaFormat.KEY_LANGUAGE) ?: "" else ""
                if (track < 0 || lang.startsWith("en")) { track = i; fmt = f }
                if (lang.startsWith("en")) break
            }
            if (track < 0 || fmt == null) throw Exception("O vídeo não tem faixa de áudio que a TV consiga ler.")
            ex.selectTrack(track)
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            if (durUs <= 0) throw Exception("Não consegui ler a duração do áudio.")
            val total = ((durUs / 1_000_000L) / CHUNK_SEC + 1).toInt()
            val first = (startAtSec / CHUNK_SEC).toInt().coerceIn(0, total - 1)
            val order = (first until total) + (0 until first)

            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(fmt, null, null, 0)
            codec.start()
            try {
                for (c in order) {
                    coroutineContext.ensureActive()
                    if (done.containsKey(c)) continue
                    val n = done.size + 1
                    onProgress("Gerando legenda com IA: parte $n de $total (lendo o áudio)…")
                    val wav = File(ctx.cacheDir, "chunk.wav")
                    val got = decodeChunk(ex, codec, c * CHUNK_SEC * 1_000_000L,
                        minOf((c + 1) * CHUNK_SEC * 1_000_000L, durUs), wav)
                    if (got < RATE) { done[c] = emptyList(); continue }   // pedaço vazio
                    onProgress("Gerando legenda com IA: parte $n de $total (enviando ao Groq)…")
                    val cues = transcribe(wav, c * CHUNK_SEC.toDouble(), onProgress)
                    wav.delete()
                    done[c] = cues
                    made++
                    saveCache()
                    onCues(cachedCues())
                }
            } finally {
                try { codec.stop() } catch (_: Exception) { }
                codec.release()
            }
        } finally {
            ex.release()
        }
        return made
    }

    /** Decodifica [startUs, endUs) em WAV 16 kHz mono. Devolve nº de amostras. */
    private suspend fun decodeChunk(ex: MediaExtractor, codec: MediaCodec, startUs: Long, endUs: Long, out: File): Long {
        ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        // flush logo depois do start() perde os dados de configuração do AAC
        if (codecUsed) codec.flush()
        codecUsed = true
        val raf = RandomAccessFile(out, "rw")
        raf.setLength(0)
        raf.write(ByteArray(44))           // cabeçalho escrito no fim
        var samples = 0L
        var inRate = 48000; var channels = 2; var isFloat = false
        try {
            val of = codec.outputFormat
            inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } catch (_: Exception) { }
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var pos = 0.0                       // posição fracionária para reamostrar
        var prev = 0f
        val outBuf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        var loops = 0
        while (!outputDone) {
            if (++loops % 200 == 0) coroutineContext.ensureActive()
            if (!inputDone) {
                val ii = codec.dequeueInputBuffer(10_000)
                if (ii >= 0) {
                    val buf = codec.getInputBuffer(ii)!!
                    val size = ex.readSampleData(buf, 0)
                    val t = ex.sampleTime
                    if (size < 0 || t >= endUs) {
                        codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(ii, 0, size, t, 0)
                        ex.advance()
                    }
                }
            }
            val oi = codec.dequeueOutputBuffer(info, 10_000)
            when {
                oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val of = codec.outputFormat
                    inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                }
                oi >= 0 -> {
                    if (info.size > 0 && info.presentationTimeUs >= startUs) {
                        val b = codec.getOutputBuffer(oi)!!.order(ByteOrder.LITTLE_ENDIAN)
                        b.position(info.offset); b.limit(info.offset + info.size)
                        val bytesPerSample = if (isFloat) 4 else 2
                        val frames = info.size / (bytesPerSample * channels)
                        val step = inRate.toDouble() / RATE
                        for (fr in 0 until frames) {
                            var sum = 0f
                            for (ch in 0 until channels) {
                                sum += if (isFloat) b.float else b.short / 32768f
                            }
                            val v = sum / channels
                            // reamostragem linear: emite enquanto a posição cair neste quadro
                            while (pos <= 1.0) {
                                val s = prev + (v - prev) * pos.toFloat()
                                val iv = (s * 32767f).toInt().coerceIn(-32768, 32767)
                                outBuf.putShort(iv.toShort())
                                samples++
                                if (outBuf.remaining() < 2) { raf.write(outBuf.array(), 0, outBuf.position()); outBuf.clear() }
                                pos += step
                            }
                            pos -= 1.0
                            prev = v
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        }
        if (outBuf.position() > 0) raf.write(outBuf.array(), 0, outBuf.position())
        // cabeçalho WAV
        val dataLen = samples * 2
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt((36 + dataLen).toInt()); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(RATE); h.putInt(RATE * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(dataLen.toInt())
        raf.seek(0); raf.write(h.array())
        raf.close()
        return samples
    }

    private suspend fun transcribe(wav: File, offset: Double, onProgress: (String) -> Unit): List<Cue> {
        var tries = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                val r = Net.postMultipart(
                    "https://api.groq.com/openai/v1/audio/transcriptions",
                    mapOf("model" to "whisper-large-v3-turbo", "response_format" to "verbose_json",
                        "language" to "en", "temperature" to "0"),
                    "file", wav, "audio/wav",
                    mapOf("Authorization" to "Bearer ${Keys.groq}")
                )
                val segs = JSONObject(r).optJSONArray("segments") ?: JSONArray()
                val out = ArrayList<Cue>()
                for (i in 0 until segs.length()) {
                    val s = segs.getJSONObject(i)
                    val text = s.optString("text").trim()
                    if (text.isEmpty()) continue
                    if (s.optDouble("no_speech_prob", 0.0) > 0.7 && s.optDouble("avg_logprob", 0.0) < -0.8) continue
                    out.add(Cue(offset + s.optDouble("start"), offset + s.optDouble("end"), text))
                }
                Subs.fixOverlaps(out)
                return out
            } catch (e: HttpError) {
                tries++
                if (e.code == 401) throw Exception("Chave do Groq recusada.")
                if (e.code == 429 && tries < 20) {
                    onProgress("Limite do Groq por hora atingido — esperando para continuar…")
                    delay(60_000); continue
                }
                if (tries < 3) { delay(5000); continue }
                throw Exception("Groq respondeu ${e.code}")
            } catch (e: java.io.IOException) {
                tries++
                if (tries < 3) { delay(5000); continue }
                throw Exception("Sem conexão com o Groq.")
            }
        }
    }
}
