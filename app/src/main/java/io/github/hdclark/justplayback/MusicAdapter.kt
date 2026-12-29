package io.github.hdclark.justplayback

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.CharacterIterator
import java.text.StringCharacterIterator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class MusicAdapter(
    private var files: List<MusicFile>,
    private val onClick: (MusicFile) -> Unit,
    private val onLongClick: (MusicFile) -> Unit
) : RecyclerView.Adapter<MusicAdapter.ViewHolder>() {

    private var tags = TagLibrary()

    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tv_name)
        val meta: TextView = view.findViewById(R.id.tv_meta)

        init {
            meta.isSelected = true
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val file = files[position]
        holder.name.text = file.name
        val sizeStr = formatSize(file.size)
        val dateStr = if (file.lastModified > 0L) {
            Instant.ofEpochSecond(file.lastModified)
                .atZone(ZoneId.systemDefault())
                .format(dateFormatter)
        } else {
            ""
        }
        val metadata = if (file.isM3u) {
            holder.itemView.context.getString(R.string.meta_playlist)
        } else {
            "$sizeStr • $dateStr"
        }
        val fileTags = if (file.isM3u) emptyList() else tags.tagsFor(file)
        holder.meta.text = SpannableStringBuilder().apply {
            fileTags.take(6).forEach { tag ->
                val start = length
                append("● ")
                setSpan(ForegroundColorSpan(tag.color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(RelativeSizeSpan(0.65f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (fileTags.size > 6) append("+${fileTags.size - 6} ")
            append(metadata)
        }
        holder.meta.contentDescription = if (fileTags.isEmpty()) null else
            holder.itemView.context.getString(R.string.tag_accessibility,
                fileTags.joinToString { it.name }, metadata)
        holder.itemView.setOnClickListener { onClick(file) }
        holder.itemView.setOnLongClickListener { onLongClick(file); true }
    }

    override fun getItemCount(): Int = files.size

    internal fun updateFiles(newFiles: List<MusicFile>, tagLibrary: TagLibrary) {
        files = newFiles
        tags = tagLibrary
        notifyDataSetChanged()
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        var value = bytes.toLong()
        val ci: CharacterIterator = StringCharacterIterator("KMGTPE")
        var current = ci.first()
        while (value >= 1024 * 1024) {
            value /= 1024
            current = ci.next()
        }
        val result = value / 1024.0
        return "%.1f %ciB".format(result, current)
    }
}
