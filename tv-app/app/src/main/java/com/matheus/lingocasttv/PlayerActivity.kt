package com.matheus.lingocasttv

import android.app.Activity
import android.graphics.BlurMaskFilter
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.content.Intent
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ceil

/**
 * Player com legenda em inglês + tradução embaixo.
 *  ←  volta para o início exato da fala anterior
 *  →  pula para a próxima fala
 *  ↑  repete a fala atual desde o início
 *  ↓  liga / desliga a tradução sempre visível (segurar ↓ revela só a fala atual)
 *  OK  pausa / continua. Pausado aparece a barra com ⚙ (opções)
 *  segurar ← / → por 2 s  volta / avança o vídeo direto, cada vez mais rápido
 *  Voltar: fecha as opções; fora delas, sai do vídeo
 */
class PlayerActivity : Activity(), EngineListener {

    private val scope = MainScope()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var box: FrameLayout
    private lateinit var subPanel: LinearLayout
    private lateinit var subEn: TextView
    private lateinit var subPt: TextView
    private lateinit var info: TextView
    private lateinit var menuScroll: ScrollView
    private lateinit var menu: LinearLayout
    private lateinit var bar: LinearLayout
    private lateinit var barTitle: TextView
    private lateinit var barTime: TextView
    private lateinit var barProgress: ProgressBar
    private lateinit var btnPlay: TextView
    private lateinit var btnGear: TextView

    private lateinit var endScreen: LinearLayout
    private lateinit var endGrid: RecyclerView
    private lateinit var endStatus: TextView
    private lateinit var endChannel: TextView
    private val endAdapter = GridAdapter({ item -> playNext(item) }, {})

    // canal do vídeo do YouTube (para "Ir para o canal")
    private var channelId = ""
    private var channelTitle = ""
    private var related: List<Item>? = null
    private var relatedJob: Job? = null

    private var engine: Engine? = null
    private var translator: Translator? = null
    private var whisperJob: Job? = null

    private var kind = "yt"
    private var id = ""
    private var title = ""
    private var thumb = ""
    private var subLine = ""
    private var filePath: String? = null
    private var cacheKey = ""

    /** Falas como vieram (YouTube, .srt, IA) */
    private var rawCues: List<Cue> = emptyList()
    /** Falas exibidas (no YouTube/IA, divididas para caber em 2 linhas) */
    private var cues: List<Cue> = emptyList()
    /** .srt do pendrive: o app só traduz e controla, não mexe nas falas */
    private var srtMode = false

    private var embedded = false
    private val embeddedCues = ArrayList<Cue>()
    private var cuesAreEmbedded = false
    private var hasSidecar = false
    private var tracksHandled = false

    private var curIdx = -2
    private var revealed = false
    private var offset = 0f
    private var autoPausedIdx = -1
    private var statusMsg = ""
    private var statusUntil = 0L
    private var lastSave = 0L
    private var ended = false
    private var ready = false

    // navegação rápida: a fala escolhida aparece na hora, antes do vídeo terminar de pular
    private var navIdx = -1
    private var navUntil = 0L

    // segurar ← / →
    private var holdKey = 0
    private var holdStart = 0L
    private var lastHoldEvent = 0L
    private var scrubbing = false
    private var scrubTarget = 0.0
    private var lastScrubSeek = 0L

    private var userPaused = false
    private var downHeld = false

    // ======================================================================
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Keys.load(this)
        Store.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        box = findViewById(R.id.videoBox)
        subPanel = findViewById(R.id.subPanel)
        subEn = findViewById(R.id.subEn)
        subPt = findViewById(R.id.subPt)
        info = findViewById(R.id.info)
        menuScroll = findViewById(R.id.menuScroll)
        menu = findViewById(R.id.menu)
        bar = findViewById(R.id.pauseBar)
        barTitle = findViewById(R.id.barTitle)
        barTime = findViewById(R.id.barTime)
        barProgress = findViewById(R.id.barProgress)
        btnPlay = findViewById(R.id.btnPlay)
        btnGear = findViewById(R.id.btnGear)
        subPt.setLayerType(View.LAYER_TYPE_SOFTWARE, null)   // necessário para o borrão

        findViewById<View>(R.id.btnPrev).setOnClickListener { prevCue() }
        findViewById<View>(R.id.btnNext).setOnClickListener { nextCue() }
        btnPlay.setOnClickListener { play() }
        btnGear.setOnClickListener { openMenu() }
        findViewById<View>(R.id.btnRelated).setOnClickListener { showEndScreen() }
        endScreen = findViewById(R.id.endScreen)
        endGrid = findViewById(R.id.endGrid)
        endStatus = findViewById(R.id.endStatus)
        endChannel = findViewById(R.id.endChannel)
        endGrid.layoutManager = GridLayoutManager(this, 4)
        endGrid.adapter = endAdapter
        endGrid.itemAnimator = null
        endChannel.setOnClickListener { openChannel() }
        findViewById<View>(R.id.endReplay).setOnClickListener {
            hideEndScreen(); ended = false; engine?.seek(0.0); play()
        }

        val it = intent
        kind = it.getStringExtra("kind") ?: ""
        id = it.getStringExtra("id") ?: ""
        title = it.getStringExtra("title") ?: ""
        thumb = it.getStringExtra("thumb") ?: ""
        subLine = it.getStringExtra("sub") ?: ""
        channelId = it.getStringExtra("channelId") ?: ""
        channelTitle = if (channelId.isNotEmpty()) subLine else ""

        // Aberto por "Abrir com" de outro app
        if (kind.isEmpty() && it.data != null) {
            kind = "file"
            val uri = it.data!!
            id = pathFromUri(uri) ?: uri.toString()
            title = File(id).nameWithoutExtension.ifEmpty { "Vídeo" }
        }
        barTitle.text = title
        if (kind == "yt") findViewById<View>(R.id.btnRelated).visibility = View.VISIBLE

        if (kind == "yt") {
            cacheKey = "yt_$id"
        } else {
            val f = File(id)
            filePath = if (f.exists()) f.absolutePath else null
            cacheKey = "file_" + (filePath?.let { p -> "${File(p).name}_${File(p).length()}" } ?: id.hashCode().toString())
            subLine = f.parentFile?.name ?: ""
        }
        offset = Store.offsetFor(cacheKey)
        applyStyle()
        translator = Translator(this, cacheKey) { refreshTranslation() }
        if (kind == "yt") startYouTube() else startLocal()
        main.post(tick)
    }

    private fun pathFromUri(uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        return try {
            contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    private fun resumeAt(): Double {
        val p = Store.positionOf(id)
        return if (p > 10) p - 2 else 0.0
    }

    // ---------------------------------------------------------------- YouTube
    private fun startYouTube() {
        engine = YouTubeEngine(this, id, resumeAt(), this).also { it.attach(box) }
        engine?.setSpeed(Store.speed)
        loadYouTubeCaptions(false)
        // canal do vídeo (para "Ir para o canal")
        scope.launch {
            try {
                val vi = withContext(Dispatchers.IO) { YouTube.videoInfo(id) } ?: return@launch
                channelId = vi.channelId; channelTitle = vi.channelTitle
                if (subLine.isEmpty()) subLine = vi.channelTitle
                if (title.isEmpty() || title == "Vídeo do YouTube") { title = vi.title; barTitle.text = title }
            } catch (_: Exception) { }
        }
    }

    // ---------------------------------------------------------------- fim do vídeo: recomendados
    private fun loadRelated() {
        if (related != null || relatedJob?.isActive == true) return
        relatedJob = scope.launch {
            val list = try { withContext(Dispatchers.IO) { YouTube.related(id, title, channelId) } } catch (_: Exception) { emptyList() }
            related = list
            if (endScreen.visibility == View.VISIBLE) fillEndScreen()
        }
    }

    private fun showEndScreen() {
        if (!ended && engine?.isPlaying == true) { userPaused = true; engine?.pause() }
        hideBar()
        subPanel.visibility = View.GONE
        endScreen.visibility = View.VISIBLE
        endChannel.text = if (channelTitle.isNotEmpty()) "📺 $channelTitle" else "📺 Canal"
        endChannel.visibility = if (channelId.isNotEmpty()) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.endTitle).text = if (ended) "A seguir" else "Recomendados  ·  Voltar retorna ao vídeo"
        if (related == null) { endStatus.text = "Carregando recomendados…"; loadRelated() }
        fillEndScreen()
    }

    private fun fillEndScreen() {
        val list = related ?: return
        endAdapter.set(list)
        endStatus.text = if (list.isEmpty()) "Não consegui carregar recomendados." else ""
        endGrid.post { (endGrid.getChildAt(0) ?: findViewById<View>(R.id.endReplay))?.requestFocus() }
    }

    private fun hideEndScreen() { endScreen.visibility = View.GONE }

    private fun playNext(item: Item) {
        saveProgress(finished = ended)
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra("kind", "yt").putExtra("id", item.id).putExtra("title", item.title)
            .putExtra("thumb", item.thumb).putExtra("sub", item.sub.substringBefore(" • ")))
        finish()
    }

    private fun openChannel() {
        if (channelId.isEmpty()) { status("Ainda carregando o canal… tente de novo", 2500); return }
        saveProgress()
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("openChannel", channelId).putExtra("channelTitle", channelTitle))
        finish()
    }

    private fun loadYouTubeCaptions(force: Boolean) {
        if (force) File(File(filesDir, "subs"), "yt_$id.json").delete()
        scope.launch {
            try {
                val (list, src) = withContext(Dispatchers.IO) {
                    YouTube.fetchCaptions(this@PlayerActivity, id) { msg -> runOnUiThread { status(msg, 15000) } }
                }
                setCues(list)
                status(if (src == "cache") "Legenda carregada" else "Legenda carregada ($src)", 2500)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                status("⚠️ ${e.message}  (⚙ → buscar de novo)", 12000)
            }
        }
    }

    // ---------------------------------------------------------------- Pendrive
    private fun startLocal() {
        val path = filePath
        val sidecar = path?.let { FilesActivity.findSidecar(File(it)) }
        hasSidecar = sidecar != null
        if (sidecar != null) {
            // Tem .srt: usa as falas exatamente como estão; o app só traduz e controla
            srtMode = true
            try {
                setCues(Subs.parse(Subs.readTextFile(sidecar)))
                status("Legenda: ${sidecar.name}", 3000)
            } catch (_: Exception) { status("⚠️ Não consegui ler ${sidecar.name}", 6000) }
        } else if (path != null) {
            val w = Whisper(this, path, cacheKey).cachedCues()
            if (w.isNotEmpty()) setCues(w)
        }
        val uri = if (path != null) Uri.fromFile(File(path)) else Uri.parse(id)
        // Sem .srt: deixa a legenda embutida (MKV) aparecer, se houver
        engine = LocalEngine(this, uri, resumeAt(), sidecar == null && cues.isEmpty(), this).also { it.attach(box) }
        engine?.setSpeed(Store.speed)
    }

    override fun onTracks(hasText: Boolean, hasEnglishText: Boolean) {
        if (kind != "file" || hasSidecar || tracksHandled) return
        tracksHandled = true
        if (cues.isEmpty() && hasEnglishText) {
            embedded = true
            status("Usando a legenda embutida no vídeo", 3000)
            return
        }
        // Sem legenda em inglês (ou geração pela metade): gera/continua com IA
        (engine as? LocalEngine)?.disableEmbeddedText()
        if (whisperJob == null) startWhisper(auto = cues.isEmpty())
    }

    override fun onEmbeddedText(text: String) {
        if (!embedded || cues.isNotEmpty() && !cuesAreEmbedded) return
        val t = engine?.position() ?: return
        val clean = text.replace(Regex("\\s+"), " ").trim()
        val last = embeddedCues.lastOrNull()
        if (clean.isEmpty()) { if (last != null && last.end > t) last.end = t; return }
        if (last != null && last.text == clean) return
        if (last != null && last.end > t) last.end = t
        val c = Cue(t, t + 8, clean)
        val pos = embeddedCues.indexOfFirst { it.start > t }.let { if (it < 0) embeddedCues.size else it }
        if (embeddedCues.none { kotlin.math.abs(it.start - t) < 0.3 && it.text == clean }) embeddedCues.add(pos, c)
        cuesAreEmbedded = true
        srtMode = true          // legenda do próprio arquivo: não mexe nas falas
        setCues(ArrayList(embeddedCues), keepIdx = true)
    }

    private fun startWhisper(auto: Boolean) {
        val path = filePath
        if (path == null) { status("⚠️ Só dá para gerar legenda de arquivo no pendrive", 5000); return }
        if (Keys.groq.isEmpty()) { status("⚠️ Sem a chave do Groq: não dá para gerar legenda", 8000); return }
        whisperJob?.cancel()
        embedded = false; cuesAreEmbedded = false; srtMode = false
        val w = Whisper(this, path, cacheKey)
        if (auto) status("Sem legenda em inglês: gerando com IA (Groq)…", 8000)
        whisperJob = scope.launch {
            try {
                val startPos = engine?.position() ?: 0.0
                val made = withContext(Dispatchers.IO) {
                    w.run(startPos,
                        onProgress = { msg -> runOnUiThread { status(msg, 60000) } },
                        onCues = { list -> runOnUiThread { setCues(list, keepIdx = true) } })
                }
                if (made > 0) status("✅ Legenda gerada para o vídeo inteiro", 4000)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                status("⚠️ ${e.message}", 10000)
            } finally { whisperJob = null }
        }
    }

    // ---------------------------------------------------------------- falas
    @Suppress("UNUSED_PARAMETER")
    private fun setCues(list: List<Cue>, keepIdx: Boolean = false) {
        rawCues = list
        cues = if (srtMode) list else fitTwoLines(list)
        curIdx = -2
        navUntil = 0
        translator?.setCues(cues)
        translator?.start(scope)
    }

    /** Largura útil do texto na tela, em pixels */
    private fun textWidth(): Int {
        val w = resources.displayMetrics.widthPixels
        return (w - dp(72) * 2 - dp(14) * 2).coerceAtLeast(dp(300))
    }

    /**
     * Divide falas longas (YouTube / IA) em partes que cabem em 2 linhas,
     * repartindo o tempo pelo tamanho de cada parte. Prefere cortar em pontuação.
     */
    private fun fitTwoLines(list: List<Cue>): List<Cue> {
        val paint = TextPaint(subEn.paint)
        paint.textSize = spToPx(26f * Store.fontScale)
        val avail = textWidth() * 1.82f        // 2 linhas, com folga para a quebra de palavras
        val out = ArrayList<Cue>(list.size + 16)
        for (c in list) {
            val w = paint.measureText(c.text)
            if (w <= avail) { out.add(c); continue }
            val parts = ceil(w / avail).toInt()
            val words = c.text.split(' ').filter { it.isNotEmpty() }
            val target = w / parts
            val pieces = ArrayList<String>()
            val sb = StringBuilder()
            for ((i, word) in words.withIndex()) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(word)
                val cur = paint.measureText(sb.toString())
                val left = words.size - i - 1
                val punct = word.last() in ",.;:?!"
                if (pieces.size < parts - 1 && left > 0 &&
                    (cur >= target || (punct && cur >= target * 0.6f) || cur >= avail * 0.97f)) {
                    pieces.add(sb.toString()); sb.setLength(0)
                }
            }
            if (sb.isNotEmpty()) pieces.add(sb.toString())
            val total = pieces.sumOf { it.length }.coerceAtLeast(1)
            var t = c.start
            val dur = (c.end - c.start).coerceAtLeast(0.5)
            for (p in pieces) {
                val d = dur * p.length / total
                out.add(Cue(t, t + d, p))
                t += d
            }
        }
        return out
    }

    private val tick = object : Runnable {
        override fun run() {
            update()
            main.postDelayed(this, 50)
        }
    }

    private fun update() {
        val e = engine ?: return
        val playing = e.isPlaying
        val pos = e.position()
        val t = pos - offset
        var idx = Subs.indexAt(cues, t)
        if (idx >= 0) {
            val c = cues[idx]
            val next = cues.getOrNull(idx + 1)
            // terminou a fala: fica na tela um pouco, a não ser que a próxima demore
            if (t > c.end + 1.5 && (next == null || next.start - c.end > 1.5)) idx = -1
        }
        // depois de ←/→/↑: segura a fala escolhida até o vídeo chegar lá
        if (navUntil > 0) {
            val target = cues.getOrNull(navIdx)
            if (target == null || now() > navUntil || idx == navIdx || (t >= target.start - 0.05 && t < target.end)) {
                navUntil = 0
            } else idx = navIdx
        }
        // pausa automática no fim de cada fala
        if (Store.autoPause && playing && !scrubbing && curIdx >= 0 && autoPausedIdx != curIdx && navUntil == 0L) {
            val c = cues.getOrNull(curIdx)
            if (c != null && t >= c.end - 0.05 && t < c.end + 0.6) {
                autoPausedIdx = curIdx
                e.pause()
            }
        }
        if (idx != curIdx) showCue(idx)

        // barra de pausa
        if (!playing && (userPaused || ended) && bar.visibility != View.VISIBLE && menuScroll.visibility != View.VISIBLE &&
            endScreen.visibility != View.VISIBLE) showBar()
        // perto do fim: já deixa os recomendados prontos
        if (kind == "yt" && related == null) { val d = e.duration(); if (d > 0 && d - pos < 60) loadRelated() }
        if (playing && bar.visibility == View.VISIBLE) hideBar()
        if (bar.visibility == View.VISIBLE) {
            val d = e.duration()
            barTime.text = Subs.fmtTime(pos) + (if (d > 0) " / " + Subs.fmtTime(d) else "") +
                (if (cues.isNotEmpty() && curIdx >= 0) "    ·    fala ${curIdx + 1} de ${cues.size}" else "")
            barProgress.progress = if (d > 0) (pos / d * 1000).toInt() else 0
        }

        if (now() - lastSave > 5000) saveProgress()
        updateInfo()
    }

    private fun now() = android.os.SystemClock.elapsedRealtime()

    private fun showCue(idx: Int) {
        curIdx = idx
        revealed = false
        translator?.focusOn(idx)
        val c = cues.getOrNull(idx)
        if (c == null) { subPanel.visibility = View.GONE; return }
        subPanel.visibility = View.VISIBLE
        subEn.text = c.text
        fitSize(subEn, c.text, 26f)
        refreshTranslation()
    }

    private fun refreshTranslation() {
        val c = cues.getOrNull(curIdx)
        val mode = Store.tradMode
        if (c == null || (mode == TradMode.DESLIGADA && !revealed)) { subPt.visibility = View.GONE; return }
        val tr = translator?.get(c.text)
        subPt.visibility = View.VISIBLE
        subPt.text = tr ?: "…"
        fitSize(subPt, tr ?: "…", 20f)
        val blur = when (mode) {
            TradMode.BORRADA -> !revealed
            TradMode.VISIVEL -> revealed      // segurar ↓ no modo visível borra só esta fala
            TradMode.DESLIGADA -> false
        }
        val radius = Store.blurLevel * 4f * resources.displayMetrics.density
        subPt.paint.maskFilter = if (blur && tr != null) BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL) else null
        subPt.invalidate()
    }

    /** Garante no máximo 2 linhas: diminui a letra desta fala se precisar (até 75%). */
    private fun fitSize(tv: TextView, text: String, baseSp: Float) {
        var size = spToPx(baseSp * Store.fontScale)
        val min = size * 0.75f
        val paint = TextPaint(tv.paint)
        val w = textWidth()
        while (true) {
            paint.textSize = size
            val lines = StaticLayout.Builder.obtain(text, 0, text.length, paint, w).build().lineCount
            if (lines <= 2 || size <= min) break
            size *= 0.92f
        }
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
    }

    private fun spToPx(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Cores, fundo e alinhamento escolhidos nas opções */
    private fun applyStyle() {
        subEn.setTextColor(Store.SUB_COLORS.getOrElse(Store.subColor) { Store.SUB_COLORS[0] }.color)
        subPt.setTextColor(Store.TR_COLORS.getOrElse(Store.trColor) { Store.TR_COLORS[0] }.color)
        val bg = Store.BG_STYLES.getOrElse(Store.bgStyle) { Store.BG_STYLES[0] }.color
        subPanel.background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(8).toFloat() }
        // sem fundo: contorno mais forte para ler em cima de imagem clara
        val shadow = if ((bg ushr 24) < 0x20) 5f else 3f
        subEn.setShadowLayer(shadow, 0f, 1.5f, 0xF0000000.toInt())
        subPt.setShadowLayer(shadow, 0f, 1.5f, 0xF0000000.toInt())
        // A caixa fica no centro da tela; dentro dela as linhas cheias são
        // justificadas e a última linha (ou a fala de uma linha só) fica centralizada.
        val justify = Store.align == 0
        subEn.gravity = Gravity.CENTER_HORIZONTAL; subPt.gravity = Gravity.CENTER_HORIZONTAL
        val lp = subPanel.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        lp.bottomMargin = dp(18 + Store.subLift * 14)
        subPanel.layoutParams = lp
        if (Build.VERSION.SDK_INT >= 26) {
            val m = if (justify) Layout.JUSTIFICATION_MODE_INTER_WORD else Layout.JUSTIFICATION_MODE_NONE
            subEn.justificationMode = m; subPt.justificationMode = m
        }
    }

    // ---------------------------------------------------------------- navegação
    /** Fala de referência: a escolhida há pouco, a que está na tela ou a última que começou */
    private fun baseIdx(): Int {
        if (navUntil > 0 && navIdx >= 0) return navIdx
        if (curIdx >= 0) return curIdx
        val e = engine ?: return -1
        return Subs.indexAt(cues, e.position() - offset)
    }

    private fun jumpTo(i: Int) {
        val e = engine ?: return
        val c = cues.getOrNull(i) ?: return
        navIdx = i
        navUntil = now() + 2000
        autoPausedIdx = i - 1
        showCue(i)                              // aparece na hora
        e.seek(c.start + offset)                // início exato da fala
        play()
    }

    private fun prevCue() {
        val e = engine ?: return
        if (cues.isEmpty()) { e.seek(e.position() - 5); return }
        val showing = navUntil > 0 || curIdx >= 0
        val b = baseIdx()
        // sem fala na tela (intervalo): volta para a que acabou de passar
        val target = if (!showing) b.coerceAtLeast(0) else (b - 1).coerceAtLeast(0)
        jumpTo(target)
    }

    private fun nextCue() {
        val e = engine ?: return
        if (cues.isEmpty()) { e.seek(e.position() + 5); return }
        val target = baseIdx() + 1
        if (target < cues.size) jumpTo(target) else e.seek(e.position() + 5)
    }

    private fun repeatCue() {
        if (cues.isEmpty()) { engine?.let { it.seek(it.position() - 5); play() }; return }
        jumpTo(baseIdx().coerceAtLeast(0))
    }

    private fun play() {
        val e = engine ?: return
        if (ended) { ended = false; if (navUntil == 0L) e.seek(0.0) }
        userPaused = false
        autoPausedIdx = curIdx
        e.play()
        hideBar()
    }

    private fun pause() {
        val e = engine ?: return
        userPaused = true
        e.pause()
        saveProgress()
        showBar()
    }

    private fun togglePlay() {
        val e = engine ?: return
        if (e.isPlaying) pause() else play()
    }

    /** ↓ rápido: tradução sempre visível  <->  modo anterior (borrada ou desligada) */
    private fun toggleAlwaysVisible() {
        if (Store.tradMode == TradMode.VISIVEL) {
            Store.tradMode = Store.hiddenMode
        } else {
            Store.hiddenMode = Store.tradMode
            Store.tradMode = TradMode.VISIVEL
        }
        revealed = false
        refreshTranslation()
        status(if (Store.tradMode == TradMode.VISIVEL) "Tradução: sempre visível" else "Tradução: ${Store.tradMode.label.lowercase()}", 1500)
    }

    private fun toggleReveal() {
        if (curIdx < 0) return
        revealed = !revealed
        refreshTranslation()
    }

    // ---------------------------------------------------------------- segurar ← / →
    /**
     * Toque: fala anterior / próxima. Segurando por mais de 2 s: o vídeo corre
     * direto (15x, depois 30x, depois 60x) até soltar. Funciona mesmo em
     * controles que repetem o toque sem avisar que é repetição.
     */
    private fun holdKeyDown(code: Int) {
        val e = engine ?: return
        val fwd = code == KeyEvent.KEYCODE_DPAD_RIGHT
        val t = now()
        if (holdKey != code || t - lastHoldEvent > 700) {       // toque novo
            if (scrubbing) endHold()
            holdKey = code; holdStart = t; lastHoldEvent = t
            if (fwd) nextCue() else prevCue()
            return
        }
        val dt = (t - lastHoldEvent) / 1000.0
        lastHoldEvent = t
        val held = t - holdStart
        if (held < 2000) return                                 // ainda não passou 2 s
        if (!scrubbing) {
            scrubbing = true
            scrubTarget = e.position()
            navUntil = 0
            e.setScrubbing(true)
            if (!e.isPlaying) e.play()
        }
        val speed = when { held < 4500 -> 15.0; held < 8000 -> 30.0; else -> 60.0 }
        scrubTarget = (scrubTarget + (if (fwd) 1 else -1) * speed * dt).coerceAtLeast(0.0)
        val d = e.duration()
        if (d > 0) scrubTarget = scrubTarget.coerceAtMost(d - 1)
        status((if (fwd) "⏩ " else "⏪ ") + Subs.fmtTime(scrubTarget) + "   (${speed.toInt()}x)", 1200)
        if (t - lastScrubSeek > 300) { lastScrubSeek = t; e.seek(scrubTarget) }
    }

    private fun endHold() {
        val e = engine
        if (scrubbing && e != null) {
            e.seek(scrubTarget)
            e.setScrubbing(false)
            curIdx = -2
            navUntil = 0
            status("▶ " + Subs.fmtTime(scrubTarget), 1200)
            play()
        }
        scrubbing = false
        holdKey = 0
    }

    // ---------------------------------------------------------------- barra de pausa
    private fun showBar() {
        if (bar.visibility == View.VISIBLE) return
        bar.visibility = View.VISIBLE
        btnPlay.requestFocus()
        bar.post { subPanel.translationY = -(bar.height - dp(10)).toFloat() }
    }

    private fun hideBar() {
        if (bar.visibility != View.VISIBLE) return
        bar.visibility = View.GONE
        subPanel.translationY = 0f
        findViewById<View>(R.id.root).requestFocus()
    }

    // ---------------------------------------------------------------- controle remoto
    override fun dispatchKeyEvent(ev: KeyEvent): Boolean {
        val code = ev.keyCode
        val isBack = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE
        // Painel de opções aberto: Voltar fecha só o painel
        if (menuScroll.visibility == View.VISIBLE) {
            if (isBack || code == KeyEvent.KEYCODE_MENU) {
                if (ev.action == KeyEvent.ACTION_UP) closeMenu()
                return true
            }
            return super.dispatchKeyEvent(ev)
        }
        // Tela de recomendados: setas andam entre os vídeos; Voltar sai
        if (endScreen.visibility == View.VISIBLE) {
            if (isBack) {
                if (ev.action == KeyEvent.ACTION_UP) {
                    // aberto pelas opções no meio do vídeo: volta para o vídeo pausado
                    if (ended) finishPlayer() else { hideEndScreen(); showBar() }
                }
                return true
            }
            return super.dispatchKeyEvent(ev)
        }
        val barOn = bar.visibility == View.VISIBLE
        if (ev.action == KeyEvent.ACTION_UP) {
            return when {
                isBack -> { finishPlayer(); true }
                (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) && holdKey != 0 -> {
                    endHold(); true
                }
                code == KeyEvent.KEYCODE_DPAD_DOWN -> { if (!downHeld) toggleAlwaysVisible(); downHeld = false; true }
                else -> super.dispatchKeyEvent(ev)
            }
        }
        if (ev.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(ev)
        val e = engine
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { if (ev.repeatCount == 0) repeatCue(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (ev.repeatCount == 0) downHeld = false
                else if (!downHeld) { downHeld = true; toggleReveal() }   // segurou: revela só esta fala
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (barOn) return super.dispatchKeyEvent(ev)       // pausado: anda entre os botões
                holdKeyDown(code)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (barOn) return super.dispatchKeyEvent(ev)       // aperta o botão em foco
                if (ev.repeatCount == 0) togglePlay(); return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { if (ev.repeatCount == 0) togglePlay(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { play(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { pause(); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { e?.let { it.seek(it.position() + 10) }; navUntil = 0; curIdx = -2; return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { e?.let { it.seek(it.position() - 10) }; navUntil = 0; curIdx = -2; return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { nextCue(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { prevCue(); return true }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> {
                if (ev.repeatCount == 0) { if (e?.isPlaying == true) pause(); openMenu() }; return true
            }
        }
        if (isBack) return true
        return super.dispatchKeyEvent(ev)
    }

    // ---------------------------------------------------------------- mensagens
    private fun status(msg: String, ms: Long) {
        statusMsg = msg
        statusUntil = now() + ms
        updateInfo()
    }

    private fun updateInfo() {
        if (now() < statusUntil && statusMsg.isNotEmpty()) {
            if (info.text.toString() != statusMsg) info.text = statusMsg
            info.visibility = View.VISIBLE
        } else info.visibility = View.GONE
    }

    // ---------------------------------------------------------------- opções (⚙)
    private fun openMenu() {
        buildMenu()
        menuScroll.visibility = View.VISIBLE
        menuScroll.scrollTo(0, 0)
        menu.getChildAt(1)?.requestFocus()
    }

    private fun closeMenu() {
        menuScroll.visibility = View.GONE
        if (bar.visibility == View.VISIBLE) btnGear.requestFocus()
        else if (engine?.isPlaying == false) showBar()
        else findViewById<View>(R.id.root).requestFocus()
    }

    /** Linha das opções: OK ou → avança o valor, ← volta. */
    private fun row(label: () -> String, change: (Int) -> Unit): TextView {
        val tv = TextView(this)
        tv.textSize = 19f
        tv.setTextColor(0xFFF2F4F7.toInt())
        tv.setPadding(dp(16), dp(13), dp(16), dp(13))
        tv.isFocusable = true
        tv.isClickable = true
        tv.setBackgroundResource(R.drawable.menu_row_bg)
        tv.text = label()
        tv.setOnClickListener { change(1); tv.text = label() }
        tv.setOnKeyListener { _, k, ev ->
            if (ev.action == KeyEvent.ACTION_DOWN && (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                change(if (k == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1); tv.text = label(); true
            } else false
        }
        menu.addView(tv, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(3) })
        return tv
    }

    private fun action(label: String, run: () -> Unit) {
        val tv = row({ label }) { _ -> closeMenu(); run() }
        tv.setOnKeyListener(null)
    }

    private fun section(text: String) {
        val h = TextView(this)
        h.text = text
        h.textSize = 14f
        h.setTextColor(0xFF4FA3FF.toInt())
        h.setPadding(dp(16), dp(14), 0, dp(4))
        menu.addView(h)
    }

    private fun cycle(cur: Int, d: Int, n: Int) = ((cur + d) % n + n) % n

    private fun refit() {
        if (!srtMode && rawCues.isNotEmpty()) setCues(rawCues, keepIdx = true) else showCue(curIdx)
    }

    private fun buildMenu() {
        menu.removeAllViews()
        val head = TextView(this)
        head.text = "⚙ Opções   ·   ← → mudam o valor   ·   Voltar fecha"
        head.textSize = 15f
        head.setTextColor(0xFF9AA4B2.toInt())
        head.setPadding(dp(16), 0, 0, dp(6))
        menu.addView(head)

        row({ "Tradução: ${Store.tradMode.label}" }) { d ->
            val v = TradMode.values()
            Store.tradMode = v[cycle(Store.tradMode.ordinal, d, v.size)]
            if (Store.tradMode != TradMode.VISIVEL) Store.hiddenMode = Store.tradMode
            revealed = false; refreshTranslation()
        }
        row({ "Borrão da tradução: " + "●".repeat(Store.blurLevel) + "○".repeat(4 - Store.blurLevel) }) { d ->
            Store.blurLevel = cycle(Store.blurLevel - 1, d, 4) + 1
            refreshTranslation()
        }

        section("APARÊNCIA")
        row({ "Cor da legenda: ${Store.SUB_COLORS[Store.subColor.coerceIn(0, Store.SUB_COLORS.size - 1)].label}" }) { d ->
            Store.subColor = cycle(Store.subColor, d, Store.SUB_COLORS.size); applyStyle()
        }
        row({ "Cor da tradução: ${Store.TR_COLORS[Store.trColor.coerceIn(0, Store.TR_COLORS.size - 1)].label}" }) { d ->
            Store.trColor = cycle(Store.trColor, d, Store.TR_COLORS.size); applyStyle()
        }
        row({ "Fundo: ${Store.BG_STYLES[Store.bgStyle.coerceIn(0, Store.BG_STYLES.size - 1)].label}" }) { d ->
            Store.bgStyle = cycle(Store.bgStyle, d, Store.BG_STYLES.size); applyStyle()
        }
        row({ "Altura da legenda: " + when {
            Store.subLift == 0 -> "padrão"
            Store.subLift < 0 -> "mais baixa"
            else -> "+${Store.subLift}" } + "   (← desce · → sobe)" }) { d ->
            Store.subLift = (Store.subLift + d).coerceIn(-1, 20); applyStyle()
        }
        row({ "Texto na caixa: " + if (Store.align == 0) "Justificado" else "Centralizado" }) { _ ->
            Store.align = 1 - Store.align; applyStyle(); showCue(curIdx)
        }
        row({ "Tamanho da legenda: ${Math.round(Store.fontScale * 100)}%" }) { d ->
            Store.fontScale = (Math.round(Store.fontScale * 10) + d).coerceIn(5, 15) / 10f
            refit()
        }

        section("REPRODUÇÃO")
        row({ "Sincronia: " + when {
            offset > 0.01f -> "legenda %.2f s depois".format(offset)
            offset < -0.01f -> "legenda %.2f s antes".format(-offset)
            else -> "normal" } }) { d ->
            offset = (Math.round(offset * 10) + d) / 10f
            Store.setOffset(cacheKey, offset)
            curIdx = -2
        }
        row({ "Velocidade: ${Store.speed}x" }) { d ->
            val speeds = listOf(0.5f, 0.75f, 0.85f, 1f, 1.25f, 1.5f)
            val i = speeds.indexOfFirst { kotlin.math.abs(it - Store.speed) < 0.01f }.let { if (it < 0) 3 else it }
            Store.speed = speeds[cycle(i, d, speeds.size)]
            engine?.setSpeed(Store.speed)
        }
        if (kind == "yt") {
            val qs = listOf(1080, 720, 480, 0)
            row({ "Qualidade do vídeo: " + when (Store.ytQuality) {
                1080 -> "1080p (Full HD)"; 720 -> "720p"; 480 -> "480p (mais leve)"; else -> "Automática" } }) { d ->
                val i = qs.indexOf(Store.ytQuality).let { if (it < 0) 0 else it }
                Store.ytQuality = qs[cycle(i, d, qs.size)]
                engine?.setQuality(Store.ytQuality)
            }
        }
        row({ "Pausar no fim de cada fala: " + if (Store.autoPause) "Sim" else "Não" }) { _ ->
            Store.autoPause = !Store.autoPause
            autoPausedIdx = curIdx
        }

        if (kind == "yt") {
            section("VÍDEO")
            action("📺 Ir para o canal" + if (channelTitle.isNotEmpty()) ": $channelTitle" else "") { openChannel() }
            action("▤ Ver recomendados") { if (engine?.isPlaying == true) pause(); showEndScreen() }
        }
        section("LEGENDA")
        if (kind == "yt") {
            val fav = Store.isFavVideo(id)
            action(if (fav) "★ Tirar dos vídeos favoritos" else "☆ Salvar nos vídeos favoritos") {
                val on = Store.toggleFavVideo(Item(Item.Kind.VIDEO, id, title, subLine, thumb))
                status(if (on) "Vídeo salvo nos favoritos" else "Vídeo removido dos favoritos", 2500)
            }
            action("↻ Buscar a legenda de novo") { loadYouTubeCaptions(true) }
        } else if (filePath != null && !hasSidecar) {
            if (whisperJob != null) action("■ Parar a geração da legenda") { whisperJob?.cancel(); status("Geração parada", 3000) }
            else action("✨ Gerar legenda com IA (Groq)") { startWhisper(auto = false) }
        }
        action("✕ Fechar") { }
    }

    // ---------------------------------------------------------------- EngineListener
    override fun onReady() {
        ready = true
        if (Store.hintCount < 6) {
            Store.hintCount = Store.hintCount + 1
            if (now() > statusUntil) status("← → falas  ·  ↑ repete  ·  ↓ tradução  ·  OK pausa (⚙ opções)", 7000)
        }
    }

    override fun onEnded() {
        ended = true
        saveProgress(finished = true)
        if (kind == "yt") showEndScreen()
    }

    override fun onError(msg: String) { status("⚠️ $msg", 600000) }

    // ---------------------------------------------------------------- ciclo de vida
    private fun saveProgress(finished: Boolean = false) {
        val e = engine ?: return
        lastSave = now()
        val d = e.duration()
        var p = e.position()
        if (p < 1 && !finished) return
        if (finished || (d > 0 && p > d - 15)) p = 0.0      // terminou: recomeça do início
        Store.saveProgress(kind, id, title, thumb, subLine, p, d)
    }

    private fun finishPlayer() {
        saveProgress()
        finish()
    }

    override fun onPause() {
        super.onPause()
        saveProgress()
        engine?.pause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        translator?.stop()
        scope.cancel()
        engine?.release()
        engine = null
        super.onDestroy()
    }
}
