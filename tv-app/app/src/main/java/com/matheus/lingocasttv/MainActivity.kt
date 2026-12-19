package com.matheus.lingocasttv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : Activity() {

    private enum class Mode { VIDEOS, CHANNELS, CHANNEL_VIDEOS, FAVS, HISTORY }

    private val scope = MainScope()
    private lateinit var grid: RecyclerView
    private lateinit var adapter: GridAdapter
    private lateinit var input: EditText
    private lateinit var header: TextView
    private lateinit var status: TextView
    private lateinit var favBtn: TextView
    private lateinit var navs: Map<Mode, TextView>

    private var mode = Mode.VIDEOS
    private var lastListMode = Mode.CHANNELS       // para onde o "voltar" do canal leva
    private var query = ""
    private var nextToken = ""
    private var loading: Job? = null
    private var channel: Item? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Keys.load(this)
        Store.init(this)
        setContentView(R.layout.activity_main)

        grid = findViewById(R.id.grid)
        input = findViewById(R.id.searchInput)
        header = findViewById(R.id.header)
        status = findViewById(R.id.status)
        favBtn = findViewById(R.id.btnFavChannel)

        adapter = GridAdapter(::open) { grid.post { loadMore() } }
        grid.layoutManager = GridLayoutManager(this, 4)
        grid.adapter = adapter
        grid.itemAnimator = null

        navs = mapOf(
            Mode.VIDEOS to findViewById(R.id.navVideos),
            Mode.CHANNELS to findViewById(R.id.navChannels),
            Mode.FAVS to findViewById(R.id.navFavs),
            Mode.HISTORY to findViewById(R.id.navHistory),
        )
        navs.forEach { (m, v) -> v.setOnClickListener { switchTo(m) } }
        findViewById<View>(R.id.navFiles).setOnClickListener {
            startActivity(Intent(this, FilesActivity::class.java))
        }
        findViewById<View>(R.id.btnSearch).setOnClickListener { doSearch() }
        findViewById<View>(R.id.btnMic).setOnClickListener { voice() }
        input.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_DONE ||
                ev?.keyCode == KeyEvent.KEYCODE_ENTER) { doSearch(); true } else false
        }
        favBtn.setOnClickListener {
            channel?.let { ch ->
                val on = Store.toggleFav(ch)
                updateFavBtn()
                Toast.makeText(this, if (on) "Canal salvo nos favoritos" else "Canal removido dos favoritos", Toast.LENGTH_SHORT).show()
            }
        }

        setupUpdater()
        // versão instalada, ao lado do nome
        findViewById<TextView>(R.id.appTitle).text = "LingoCast TV  v" + Updater.currentVersion(this)
        if (Keys.youtube.isEmpty()) status.text = "⚠️ Este APK está sem a chave do YouTube: a busca não vai funcionar."
        switchTo(if (Store.history().isNotEmpty()) Mode.HISTORY else Mode.VIDEOS)
        handleIntent(intent)
    }

    private var lastUpdateCheck = 0L

    override fun onResume() {
        super.onResume()
        // confere atualização também ao voltar para o app (no máximo a cada 10 min)
        if (System.currentTimeMillis() - lastUpdateCheck > 10 * 60_000) checkUpdate()
        if (mode == Mode.HISTORY) showHistory()
        if (mode == Mode.FAVS) adapter.set(Store.favChannels() + Store.favVideos())
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** "Ir para o canal" vindo do player */
    private fun handleIntent(i: Intent?) {
        val cid = i?.getStringExtra("openChannel") ?: return
        i.removeExtra("openChannel")
        val name = i.getStringExtra("channelTitle") ?: "Canal"
        mode = Mode.CHANNELS
        open(Item(Item.Kind.CHANNEL, cid, name))
        // foto do canal, para ficar bonito nos favoritos
        scope.launch {
            val th = withContext(Dispatchers.IO) { YouTube.channelThumb(cid) }
            if (th.isNotEmpty() && channel?.id == cid) channel = channel?.copy(thumb = th)
        }
    }

    private fun switchTo(m: Mode) {
        mode = m
        navs.forEach { (k, v) -> v.isSelected = (k == m) || (m == Mode.CHANNEL_VIDEOS && k == lastListMode) }
        findViewById<View>(R.id.searchRow).visibility =
            if (m == Mode.VIDEOS || m == Mode.CHANNELS) View.VISIBLE else View.GONE
        favBtn.visibility = if (m == Mode.CHANNEL_VIDEOS) View.VISIBLE else View.GONE
        loading?.cancel()
        when (m) {
            Mode.VIDEOS -> {
                input.hint = "Buscar vídeos (ex.: english with lucy)"
                header.text = if (query.isEmpty()) "Buscar vídeos no YouTube" else "Vídeos: $query"
                if (query.isNotEmpty()) runSearch(true) else { adapter.set(emptyList()); status.text = "" }
            }
            Mode.CHANNELS -> {
                input.hint = "Buscar canais (ex.: bbc learning english)"
                header.text = "Buscar canais"
                if (query.isNotEmpty()) runSearch(true) else { adapter.set(emptyList()); status.text = "" }
            }
            Mode.FAVS -> {
                header.text = "Favoritos"
                val l = Store.favChannels() + Store.favVideos()
                adapter.set(l)
                status.text = if (l.isEmpty()) "Nada salvo ainda. Canal: \"☆ Favoritar canal\". Vídeo: menu ↑ do player." else ""
                if (l.isNotEmpty()) grid.post { grid.getChildAt(0)?.requestFocus() }
            }
            Mode.HISTORY -> showHistory()
            Mode.CHANNEL_VIDEOS -> { }
        }
    }

    // ---------------- atualização dentro do app ----------------
    private var update: Updater.Info? = null
    private var updating = false

    private fun setupUpdater() {
        val btn = findViewById<TextView>(R.id.navUpdate)
        btn.setOnClickListener {
            val info = update ?: return@setOnClickListener
            if (updating) return@setOnClickListener
            if (!Updater.ensurePermission(this)) {
                Toast.makeText(this, "Permita instalar apps para o LingoCast TV e toque em Atualizar de novo",
                    Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            updating = true
            scope.launch {
                try {
                    val apk = withContext(Dispatchers.IO) {
                        Updater.download(this@MainActivity, info.url) { pc -> runOnUiThread { btn.text = "⬇ Baixando $pc%" } }
                    }
                    btn.text = "⬇ Instalar"
                    Updater.install(this@MainActivity, apk)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) {
                    btn.text = "⬇ Atualizar"
                    Toast.makeText(this@MainActivity, "Não consegui baixar a atualização: ${e.message}", Toast.LENGTH_LONG).show()
                } finally { updating = false }
            }
        }
    }

    private fun checkUpdate() {
        lastUpdateCheck = System.currentTimeMillis()
        val btn = findViewById<TextView>(R.id.navUpdate)
        scope.launch {
            val info = try { withContext(Dispatchers.IO) { Updater.check(this@MainActivity) } } catch (_: Exception) { null }
            if (info != null && !updating) {
                val first = update?.versionCode != info.versionCode
                update = info
                btn.visibility = View.VISIBLE
                btn.text = "⬇ Atualizar"
                // aviso no meio da tela (uma vez por versão nova)
                if (first && !isFinishing) {
                    android.app.AlertDialog.Builder(this@MainActivity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Atualização disponível")
                        .setMessage("Há uma versão nova do LingoCast TV (versão ${info.versionCode}). Instalar agora?")
                        .setPositiveButton("Atualizar") { _, _ -> btn.performClick() }
                        .setNegativeButton("Depois", null)
                        .show()
                }
            }
        }
    }

    private fun showHistory() {
        header.text = "Continuar assistindo"
        val l = Store.history().map {
            val dur = it.optDouble("dur", 0.0)
            val kind = if (it.optString("kind") == "file") Item.Kind.FILE else Item.Kind.VIDEO
            Item(kind, it.optString("id"), it.optString("title"), it.optString("sub"), it.optString("thumb"),
                if (dur > 0) Subs.fmtTime(dur) else "",
                if (dur > 0) (it.optDouble("pos", 0.0) / dur).toFloat() else -1f)
        }
        adapter.set(l)
        status.text = if (l.isEmpty()) "Nada assistido ainda." else ""
    }

    private fun doSearch() {
        query = input.text.toString().trim()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
        if (query.isEmpty()) return
        val id = YouTube.extractId(query)
        if (id != null && query.length > 11) {   // colou um link do YouTube
            openVideo(Item(Item.Kind.VIDEO, id, "Vídeo do YouTube", "", "https://i.ytimg.com/vi/$id/mqdefault.jpg"))
            return
        }
        if (mode == Mode.VIDEOS) header.text = "Vídeos: $query"
        runSearch(true)
    }

    private fun runSearch(fresh: Boolean) {
        if (fresh) { nextToken = ""; adapter.set(emptyList()) }
        loading?.cancel()
        status.text = "Carregando…"
        val m = mode; val q = query; val ch = channel; val token = nextToken
        loading = scope.launch {
            try {
                val page = withContext(Dispatchers.IO) {
                    when (m) {
                        Mode.CHANNELS -> YouTube.searchChannels(q, token)
                        Mode.CHANNEL_VIDEOS -> YouTube.searchVideos("", token, ch!!.id)
                        else -> YouTube.searchVideos(q, token)
                    }
                }
                if (m != mode) return@launch
                nextToken = page.next
                val firstLoad = adapter.itemCount == 0
                adapter.add(page.items)
                status.text = if (adapter.itemCount == 0) "Nada encontrado." else ""
                if (firstLoad && page.items.isNotEmpty()) grid.post { grid.getChildAt(0)?.requestFocus() }
                // página cheia de Shorts: busca a próxima sozinho
                if (page.items.isEmpty() && nextToken.isNotEmpty() && adapter.itemCount == 0) runSearch(false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = "⚠️ " + (e.message ?: "Erro na busca")
            }
        }
    }

    private fun loadMore() {
        if (loading?.isActive == true || nextToken.isEmpty()) return
        if (mode == Mode.VIDEOS || mode == Mode.CHANNELS || mode == Mode.CHANNEL_VIDEOS) runSearch(false)
    }

    private fun open(it: Item) {
        when (it.kind) {
            Item.Kind.VIDEO -> openVideo(it)
            Item.Kind.FILE -> {
                if (!File(it.id).exists()) {
                    Toast.makeText(this, "Arquivo não encontrado. O pendrive está conectado?", Toast.LENGTH_LONG).show()
                    return
                }
                startActivity(Intent(this, PlayerActivity::class.java)
                    .putExtra("kind", "file").putExtra("id", it.id).putExtra("title", it.title))
            }
            Item.Kind.CHANNEL -> {
                lastListMode = if (mode == Mode.FAVS) Mode.FAVS else Mode.CHANNELS
                channel = it
                mode = Mode.CHANNEL_VIDEOS
                switchTo(Mode.CHANNEL_VIDEOS)
                header.text = "📺 " + it.title
                updateFavBtn()
                runSearch(true)
            }
        }
    }

    private fun openVideo(it: Item) {
        startActivity(Intent(this, PlayerActivity::class.java)
            .putExtra("kind", "yt").putExtra("id", it.id).putExtra("title", it.title)
            .putExtra("thumb", it.thumb).putExtra("sub", it.sub.substringBefore(" • ")))
    }

    private fun updateFavBtn() {
        val ch = channel ?: return
        favBtn.text = if (Store.isFav(ch.id)) "★ Favorito" else "☆ Favoritar canal"
    }

    private fun voice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Diga o que buscar")
        try { startActivityForResult(i, 7) }
        catch (_: Exception) { Toast.makeText(this, "Busca por voz indisponível nesta TV", Toast.LENGTH_SHORT).show() }
    }

    @Deprecated("API antiga, suficiente aqui")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 7 && resultCode == RESULT_OK) {
            val t = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
            input.setText(t)
            doSearch()
        }
    }

    @Deprecated("API antiga, suficiente aqui")
    override fun onBackPressed() {
        if (mode == Mode.CHANNEL_VIDEOS) { channel = null; switchTo(lastListMode); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }
}
