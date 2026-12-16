package com.matheus.lingocasttv

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.storage.StorageManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File

/** Navegador de pastas do pendrive (e do armazenamento interno). */
class FilesActivity : Activity() {

    companion object {
        val VIDEO_EXT = setOf("mp4", "mkv", "avi", "mov", "m4v", "webm", "ts", "m2ts", "wmv", "flv", "3gp", "mpg", "mpeg")
        val SUB_EXT = listOf("srt", "vtt")

        /** Acha a legenda ao lado do vídeo: filme.srt, filme.en.srt, filme.eng.srt… */
        fun findSidecar(video: File): File? {
            val dir = video.parentFile ?: return null
            val base = video.nameWithoutExtension
            val files = dir.listFiles() ?: return null
            val subs = files.filter { it.extension.lowercase() in SUB_EXT }
            val exact = subs.firstOrNull { it.nameWithoutExtension.equals(base, true) }
            if (exact != null) return exact
            val sameBase = subs.filter { it.name.startsWith("$base.", true) }
            return sameBase.firstOrNull { Regex("\\.(en|eng|english)\\.", RegexOption.IGNORE_CASE).containsMatchIn(it.name) }
                ?: sameBase.firstOrNull()
                ?: (if (files.count { it.extension.lowercase() in VIDEO_EXT } == 1 && subs.size == 1) subs[0] else null)
        }

        fun volumes(ctx: Context): List<Pair<String, File>> {
            val out = ArrayList<Pair<String, File>>()
            val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            try {
                for (v in sm.storageVolumes) {
                    val dir: File? = if (Build.VERSION.SDK_INT >= 30) v.directory else try {
                        v.javaClass.getMethod("getPath").invoke(v) as? String
                    } catch (_: Exception) { null }?.let { File(it) }
                    if (dir == null || !dir.exists()) continue
                    val name = (if (v.isRemovable) "💾 " else "📁 ") + (v.getDescription(ctx) ?: dir.name)
                    out.add(name to dir)
                }
            } catch (_: Exception) { }
            // Reserva: algumas TVs não listam o pendrive acima
            File("/storage").listFiles()?.forEach { f ->
                if (f.name != "self" && f.name != "emulated" && f.isDirectory && out.none { it.second.absolutePath == f.absolutePath })
                    out.add("💾 Pendrive (${f.name})" to f)
            }
            if (out.isEmpty()) out.add("📁 Armazenamento interno" to File("/storage/emulated/0"))
            return out
        }
    }

    private data class Entry(val icon: String, val name: String, val info: String, val file: File?)

    private lateinit var list: RecyclerView
    private lateinit var pathView: TextView
    private var current: File? = null       // null = lista de unidades
    private val entries = ArrayList<Entry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        setContentView(R.layout.activity_files)
        list = findViewById(R.id.list)
        pathView = findViewById(R.id.path)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = Adapter()
        list.itemAnimator = null

        if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
        } else start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        start()
    }

    private fun start() {
        val last = Store.lastFolder()
        val f = if (last.isNotEmpty()) File(last) else null
        show(if (f != null && f.isDirectory && f.canRead()) f else null)
    }

    private fun show(dir: File?) {
        current = dir
        entries.clear()
        if (dir == null) {
            pathView.text = "Escolha o pendrive"
            volumes(this).forEach { (n, f) -> entries.add(Entry("", n, "", f)) }
        } else {
            pathView.text = dir.absolutePath
            Store.setLastFolder(dir.absolutePath)
            entries.add(Entry("⬆️", "Voltar", "", null))
            val files = dir.listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
            if (files.isEmpty() && !dir.canRead()) {
                entries.add(Entry("⚠️", "Sem permissão para ler esta pasta", "", null))
            }
            files.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
                .forEach { entries.add(Entry("📁", it.name, "", it)) }
            files.filter { it.isFile && it.extension.lowercase() in VIDEO_EXT }.sortedBy { it.name.lowercase() }
                .forEach {
                    val hasSub = findSidecar(it) != null
                    val pos = Store.positionOf(it.absolutePath)
                    val info = (if (hasSub) "📄 legenda  " else "") +
                        (if (pos > 30) "▶ ${Subs.fmtTime(pos)}  " else "") + sizeOf(it.length())
                    entries.add(Entry("🎬", it.name, info, it))
                }
        }
        list.adapter?.notifyDataSetChanged()
        list.scrollToPosition(0)
        list.post { list.getChildAt(if (dir != null && entries.size > 1) 1 else 0)?.requestFocus() }
    }

    private fun sizeOf(b: Long) = if (b > 1_000_000_000) "%.1f GB".format(b / 1e9) else "%d MB".format(b / 1_000_000)

    private fun click(e: Entry) {
        val f = e.file
        when {
            f == null && e.name == "Voltar" -> up()
            f == null -> { }
            f.isDirectory -> show(f)
            else -> startActivity(Intent(this, PlayerActivity::class.java)
                .putExtra("kind", "file").putExtra("id", f.absolutePath).putExtra("title", f.nameWithoutExtension))
        }
    }

    private fun up() {
        val c = current ?: return finish()
        val isRoot = volumes(this).any { it.second.absolutePath == c.absolutePath }
        show(if (isRoot) null else c.parentFile)
    }

    @Deprecated("API antiga, suficiente aqui")
    override fun onBackPressed() {
        if (current == null) { Store.setLastFolder(""); @Suppress("DEPRECATION") super.onBackPressed() }
        else up()
    }

    override fun onResume() {
        super.onResume()
        if (current != null) show(current)   // atualiza o "▶ continuar"
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false)
            return object : RecyclerView.ViewHolder(v) {}
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
            val e = entries[pos]
            h.itemView.findViewById<TextView>(R.id.fileIcon).text = e.icon
            h.itemView.findViewById<TextView>(R.id.fileName).text = e.name
            h.itemView.findViewById<TextView>(R.id.fileInfo).text = e.info
            h.itemView.setOnClickListener { click(e) }
        }
        override fun getItemCount() = entries.size
    }
}
