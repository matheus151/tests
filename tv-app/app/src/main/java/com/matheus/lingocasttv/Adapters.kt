package com.matheus.lingocasttv

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** Grade de vídeos/canais com destaque de foco para o controle remoto. */
class GridAdapter(
    private val onClick: (Item) -> Unit,
    private val onNearEnd: () -> Unit
) : RecyclerView.Adapter<GridAdapter.VH>() {

    val items = ArrayList<Item>()

    fun set(list: List<Item>) { items.clear(); items.addAll(list); notifyDataSetChanged() }
    fun add(list: List<Item>) { val s = items.size; items.addAll(list); notifyItemRangeInserted(s, list.size) }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val box: FrameLayout = v.findViewById(R.id.thumbBox)
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val icon: TextView = v.findViewById(R.id.icon)
        val badge: TextView = v.findViewById(R.id.badge)
        val progress: ProgressBar = v.findViewById(R.id.progress)
        val title: TextView = v.findViewById(R.id.title)
        val sub: TextView = v.findViewById(R.id.subtitle)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_video, parent, false)
        v.setOnFocusChangeListener { view, has ->
            view.animate().scaleX(if (has) 1.06f else 1f).scaleY(if (has) 1.06f else 1f).setDuration(120).start()
            view.elevation = if (has) 12f else 0f
        }
        return VH(v)
    }

    override fun onBindViewHolder(h: VH, pos: Int) {
        val it = items[pos]
        val w = h.itemView.resources.displayMetrics.widthPixels
        // 4 colunas, miniatura 16:9
        val colW = (w - (96 + 12 + 64) * h.itemView.resources.displayMetrics.density) / 4
        h.box.layoutParams.height = (colW * 9 / 16).toInt()
        h.title.text = it.title
        h.sub.text = it.sub
        h.badge.visibility = if (it.duration.isNotEmpty()) View.VISIBLE else View.GONE
        h.badge.text = it.duration
        h.progress.visibility = if (it.progress > 0.02f) View.VISIBLE else View.GONE
        h.progress.progress = (it.progress.coerceIn(0f, 1f) * 1000).toInt()
        if (it.kind == Item.Kind.FILE && it.thumb.isEmpty()) {
            h.icon.visibility = View.VISIBLE; h.icon.text = "🎬"
            h.thumb.setImageDrawable(null)
        } else {
            h.icon.visibility = View.GONE
            ImageLoader.load(h.thumb, it.thumb)
        }
        h.itemView.setOnClickListener { _ -> onClick(it) }
        if (pos >= items.size - 8) onNearEnd()
    }

    override fun getItemCount() = items.size
}
