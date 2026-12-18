package com.matheus.lingocasttv

import android.app.Activity
import android.graphics.BlurMaskFilter
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.TypedValue
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Player com legenda em inglês + tradução embaixo.
 *  ←  volta para a fala anterior (ou repete a atual, se já passou 1 s dela)
 *  →  pula para a próxima fala
 *  OK  pausa / continua
 *  ↓  liga / desliga a tradução sempre visível (segurar ↓ revela só a fala atual)
 *  ↑  menu (modo da tradução, borrão, tamanho, sincronia, velocidade…)
 *  segurar ← / →  volta / avança 10 s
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

    private var cues: List<Cue> = emptyList()
    private var embedded = false                    // legenda embutida no arquivo
    private val embeddedCues = ArrayList<Cue>()
    private var curIdx = -2
    private var revealed = false
    private var offset = 0f
    private var autoPausedIdx = -1
    private var statusMsg = ""
    private var statusUntil = 0L
    private var lastSave = 0L
    private var ended = false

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
        subPt.setLayerType(View.LAYER_TYPE_SOFTWARE, null)   // necessário para o borrão
        applyFont()

        val it = intent
        kind = it.getStringExtra("kind") ?: ""
        id = it.getStringExtra("id") ?: ""
        title = it.getStringExtra("title") ?: ""
        thumb = it.getStringExtra("thumb") ?: ""
        subLine = it.getStringExtra("sub") ?: ""

        // Aberto por "Abrir com" de outro app
        if (kind.isEmpty() && it.data != null) {
            kind = "file"
            val uri = it.data!!
            id = pathFromUri(uri) ?: uri.toString()
            title = File(id).nameWithoutExtension.ifEmpty { "Vídeo" }
        }

        if (kind == "yt") {
            cacheKey = "yt_$id"
        } else {
            val f = File(id)
            filePath = if (f.exists()) f.absolutePath else null
            cacheKey = "file_" + (filePath?.let { p -> "${File(p).name}_${File(p).length()}" } ?: id.hashCode().toString())
            subLine = f.parentFile?.name ?: ""
        }
        offset = Store.offsetFor(cacheKey)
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
                status("⚠️ ${e.message}  (↑ menu → tentar de novo)", 12000)
            }
        }
    }

    // ---------------------------------------------------------------- Pendrive
    private fun startLocal() {
        val path = filePath
        val sidecar = path?.let { FilesActivity.findSidecar(File(it)) }
        hasSidecar = sidecar != null
        if (sidecar != null) {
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

    private var hasSidecar = false
    private var tracksHandled = false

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
        // insere em ordem (o usuário pode ter voltado no vídeo)
        val c = Cue(t, t + 8, clean)
        val pos = embeddedCues.indexOfFirst { it.start > t }.let { if (it < 0) embeddedCues.size else it }
        if (embeddedCues.none { kotlin.math.abs(it.start - t) < 0.3 && it.text == clean }) embeddedCues.add(pos, c)
        cuesAreEmbedded = true
        cues = ArrayList(embeddedCues)
        translator?.setCues(cues)
        translator?.start(scope)
    }
    private var cuesAreEmbedded = false

    private fun startWhisper(auto: Boolean) {
        val path = filePath
        if (path == null) { status("⚠️ Só dá para gerar legenda de arquivo no pendrive", 5000); return }
        if (Keys.groq.isEmpty()) { status("⚠️ APK sem a chave do Groq: não dá para gerar legenda", 8000); return }
        whisperJob?.cancel()
        embedded = false; cuesAreEmbedded = false
        val w = Whisper(this, path, cacheKey)
        if (auto) status("Sem legenda em inglês: gerando com IA (Groq)…", 8000)
        whisperJob = scope.launch {
            try {
                val startPos = engine?.position() ?: 0.0
                val made = withContext(Dispatchers.IO) {
                    w.run(startPos,
                        onProgress = { msg -> runOnUiThread { status(msg, 60000) } },
                        onCues = { list -> runOnUiThread { setCues(list) } })
                }
                if (made > 0) status("✅ Legenda gerada para o vídeo inteiro", 4000)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                status("⚠️ ${e.message}", 10000)
            } finally { whisperJob = null }
        }
    }

    // ---------------------------------------------------------------- legendas
    private fun setCues(list: List<Cue>) {
        cues = list
        curIdx = -2
        translator?.setCues(list)
        translator?.start(scope)
    }

    private val tick = object : Runnable {
        override fun run() {
            update()
            main.postDelayed(this, 100)
        }
    }

    private fun update() {
        val e = engine ?: return
        val pos = e.position()
        val t = pos - offset
        var idx = Subs.indexAt(cues, t)
        if (idx >= 0) {
            val c = cues[idx]
            // depois do fim da fala: mantém na tela se a próxima vier logo
            val next = cues.getOrNull(idx + 1)
            if (t > c.end + 2.0 && (next == null || next.start - c.end > 2.0)) idx = -1
        }
        // pausa automática no fim de cada fala
        if (Store.autoPause && e.isPlaying && curIdx >= 0 && autoPausedIdx != curIdx) {
            val c = cues.getOrNull(curIdx)
            if (c != null && t >= c.end - 0.05 && t < c.end + 0.6) {
                autoPausedIdx = curIdx
                e.pause()
                showInfo()
            }
        }
        if (idx != curIdx) {
            curIdx = idx
            revealed = false
            renderCue()
            translator?.focusOn(idx)
        }
        if (now() - lastSave > 5000) saveProgress()
        updateInfo()
    }

    private fun now() = android.os.SystemClock.elapsedRealtime()

    private fun renderCue() {
        val c = cues.getOrNull(curIdx)
        if (c == null) { subPanel.visibility = View.GONE; return }
        subPanel.visibility = View.VISIBLE
        subEn.text = c.text
        refreshTranslation()
    }

    private fun refreshTranslation() {
        val c = cues.getOrNull(curIdx)
        val mode = Store.tradMode
        if (c == null || (mode == TradMode.DESLIGADA && !revealed)) { subPt.visibility = View.GONE; return }
        val tr = translator?.get(c.text)
        subPt.visibility = View.VISIBLE
        subPt.text = tr ?: "…"
        val blur = when (mode) {
            TradMode.BORRADA -> !revealed
            TradMode.VISIVEL -> revealed      // ↓ no modo visível borra só esta fala
            TradMode.DESLIGADA -> false
        }
        val radius = Store.blurLevel * 4f * resources.displayMetrics.density
        subPt.paint.maskFilter = if (blur && tr != null) BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL) else null
        subPt.invalidate()
    }

    private fun applyFont() {
        val s = Store.fontScale
        subEn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f * s)
        subPt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f * s)
    }

    // ---------------------------------------------------------------- navegação
    private fun seekToCue(i: Int) {
        val c = cues.getOrNull(i) ?: return
        curIdx = -2
        autoPausedIdx = i - 1
        engine?.seek(c.start + offset - 0.05)
        engine?.play()
    }

    private fun prevCue() {
        val e = engine ?: return
        if (cues.isEmpty()) { e.seek(e.position() - 5); return }
        val t = e.position() - offset
        val i = Subs.indexAt(cues, t)
        if (i < 0) { seekToCue(0); return }
        // já passou 1 s desta fala: repete ela; logo no começo dela, volta uma
        if (t - cues[i].start > 1.0) seekToCue(i) else seekToCue(maxOf(0, i - 1))
        showInfo()
    }

    private fun nextCue() {
        val e = engine ?: return
        val t = e.position() - offset
        val i = Subs.indexAt(cues, t)
        if (i + 1 < cues.size) seekToCue(i + 1)
        else e.seek(e.position() + 5)
        showInfo()
    }

    private fun togglePlay() {
        val e = engine ?: return
        if (ended) { ended = false; e.seek(0.0); e.play(); return }
        if (e.isPlaying) { e.pause(); saveProgress() } else { autoPausedIdx = curIdx; e.play() }
        showInfo()
    }

    private var downHeld = false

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
        status(if (Store.tradMode == TradMode.VISIVEL) "Tradução: sempre visível" else "Tradução: ${Store.tradMode.label.lowercase()}", 1800)
    }

    private fun toggleReveal() {
        if (curIdx < 0) { showInfo(); return }
        revealed = !revealed
        refreshTranslation()
    }

    override fun dispatchKeyEvent(ev: KeyEvent): Boolean {
        val code = ev.keyCode
        if (menuScroll.visibility == View.VISIBLE) {
            if (ev.action == KeyEvent.ACTION_DOWN &&
                (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU)) { closeMenu(); return true }
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) return true
            return super.dispatchKeyEvent(ev)
        }
        if (ev.action == KeyEvent.ACTION_UP) {
            return when (code) {
                KeyEvent.KEYCODE_BACK -> { finishPlayer(); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (!downHeld) toggleAlwaysVisible(); downHeld = false; true }
                else -> super.dispatchKeyEvent(ev)
            }
        }
        if (ev.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(ev)
        val e = engine
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val fwd = code == KeyEvent.KEYCODE_DPAD_RIGHT
                if (ev.repeatCount == 0) { if (fwd) nextCue() else prevCue() }
                else if (ev.repeatCount % 3 == 0 && e != null) {
                    e.seek(e.position() + if (fwd) 10 else -10); curIdx = -2; showInfo()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                if (ev.repeatCount == 0) togglePlay(); return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { e?.play(); showInfo(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { e?.pause(); showInfo(); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { e?.let { it.seek(it.position() + 10) }; curIdx = -2; showInfo(); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { e?.let { it.seek(it.position() - 10) }; curIdx = -2; showInfo(); return true }
            KeyEvent.KEYCODE_MEDIA_NEXT -> { nextCue(); return true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { prevCue(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (ev.repeatCount == 0) downHeld = false
                else if (!downHeld) { downHeld = true; toggleReveal() }   // segurou: revela só esta fala
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_SETTINGS -> { if (ev.repeatCount == 0) openMenu(); return true }
            KeyEvent.KEYCODE_BACK -> return true
        }
        return super.dispatchKeyEvent(ev)
    }

    // ---------------------------------------------------------------- informações
    private fun status(msg: String, ms: Long) {
        statusMsg = msg
        statusUntil = now() + ms
        updateInfo()
    }

    private var infoUntil = 0L
    private fun showInfo() { infoUntil = now() + 2500; updateInfo() }

    private fun updateInfo() {
        val e = engine ?: return
        val t0 = now()
        val lines = ArrayList<String>()
        if (t0 < infoUntil || !e.isPlaying) {
            val d = e.duration()
            val icon = if (e.isPlaying) "▶" else "⏸"
            var l = "$icon  ${Subs.fmtTime(e.position())}" + (if (d > 0) " / ${Subs.fmtTime(d)}" else "")
            if (cues.isNotEmpty() && curIdx >= 0) l += "    fala ${curIdx + 1}/${cues.size}"
            lines.add(l)
            if (!e.isPlaying && title.isNotEmpty()) lines.add(0, title)
        }
        if (t0 < statusUntil && statusMsg.isNotEmpty()) lines.add(statusMsg)
        if (lines.isEmpty()) { info.visibility = View.GONE; return }
        val txt = lines.joinToString("\n")
        if (info.text.toString() != txt) info.text = txt
        info.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- menu ↑
    private fun openMenu() {
        buildMenu()
        menuScroll.visibility = View.VISIBLE
        menu.getChildAt(1)?.requestFocus()
    }

    private fun closeMenu() {
        menuScroll.visibility = View.GONE
        findViewById<View>(R.id.root).requestFocus()
    }

    /** Linha do menu: OK ou → avança o valor, ← volta. */
    private fun row(label: () -> String, change: (Int) -> Unit): TextView {
        val tv = TextView(this)
        tv.textSize = 19f
        tv.setTextColor(0xFFF2F4F7.toInt())
        tv.setPadding(dp(16), dp(14), dp(16), dp(14))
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
        menu.addView(tv, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        return tv
    }

    private fun action(label: String, run: () -> Unit) {
        val tv = row({ label }) { _ -> closeMenu(); run() }
        tv.setOnKeyListener(null)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildMenu() {
        menu.removeAllViews()
        val head = TextView(this)
        head.text = "Ajustes  ·  ← → mudam o valor"
        head.textSize = 16f
        head.setTextColor(0xFF9AA4B2.toInt())
        head.setPadding(dp(16), 0, 0, dp(12))
        menu.addView(head)

        row({ "Tradução: ${Store.tradMode.label}" }) { d ->
            val v = TradMode.values()
            Store.tradMode = v[(Store.tradMode.ordinal + d + v.size) % v.size]
            if (Store.tradMode != TradMode.VISIVEL) Store.hiddenMode = Store.tradMode
            revealed = false; refreshTranslation()
        }
        row({ "Borrão da tradução: " + "●".repeat(Store.blurLevel) + "○".repeat(4 - Store.blurLevel) }) { d ->
            Store.blurLevel = (Store.blurLevel + d).let { if (it > 4) 1 else if (it < 1) 4 else it }
            refreshTranslation()
        }
        row({ "Tamanho da legenda: ${(Store.fontScale * 100).toInt()}%" }) { d ->
            Store.fontScale = (Math.round(Store.fontScale * 10) + d).coerceIn(5, 15) / 10f
            applyFont()
        }
        row({ "Sincronia: " + when {
            offset > 0.01f -> "legenda %.2f s depois".format(offset)
            offset < -0.01f -> "legenda %.2f s antes".format(-offset)
            else -> "normal" } }) { d ->
            offset = ((offset * 4).toInt() + d) / 4f
            Store.setOffset(cacheKey, offset)
            curIdx = -2
        }
        row({ "Velocidade: ${Store.speed}x" }) { d ->
            val speeds = listOf(0.5f, 0.75f, 0.85f, 1f, 1.25f, 1.5f)
            val i = speeds.indexOfFirst { kotlin.math.abs(it - Store.speed) < 0.01f }.let { if (it < 0) 3 else it }
            Store.speed = speeds[(i + d + speeds.size) % speeds.size]
            engine?.setSpeed(Store.speed)
        }
        row({ "Pausar no fim de cada fala: " + if (Store.autoPause) "Sim" else "Não" }) { _ ->
            Store.autoPause = !Store.autoPause
            autoPausedIdx = curIdx
        }
        if (kind == "yt") {
            val fav = Store.isFavVideo(id)
            action(if (fav) "★ Tirar dos vídeos favoritos" else "☆ Salvar nos vídeos favoritos") {
                val on = Store.toggleFavVideo(Item(Item.Kind.VIDEO, id, title, subLine, thumb))
                status(if (on) "Vídeo salvo nos favoritos" else "Vídeo removido dos favoritos", 2500)
            }
            action("↻ Buscar a legenda de novo") { loadYouTubeCaptions(true) }
        } else if (filePath != null) {
            if (whisperJob != null) action("■ Parar a geração da legenda") { whisperJob?.cancel(); status("Geração parada", 3000) }
            else action("✨ Gerar legenda com IA (Groq)") { startWhisper(auto = false) }
        }
        action("✕ Fechar menu") { }
    }

    // ---------------------------------------------------------------- EngineListener
    override fun onReady() {
        showInfo()
        // dica nas primeiras vezes: onde fica o ajuste do tamanho da letra
        if (Store.hintCount < 6) {
            Store.hintCount = Store.hintCount + 1
            if (now() > statusUntil) status("Dica: ↓ liga/desliga a tradução · ↑ abre o menu (tamanho da letra…)", 6000)
        }
    }

    override fun onEnded() {
        ended = true
        saveProgress(finished = true)
        status("Fim do vídeo — OK para ver de novo, voltar para sair", 600000)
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
