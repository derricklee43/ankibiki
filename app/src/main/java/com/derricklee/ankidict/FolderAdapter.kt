package com.derricklee.ankidict

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * Folder list adapter for the 辞書 -> フォルダー sub-tab: folder name + word count
 * (plus skip-inbox badge when set), tap to open the inline folder view, long-press to delete
 * (words are only unassigned, never destroyed).
 */
class FolderAdapter(
    private val onOpenFolder: (WordFolder) -> Unit,
    private val onDeleteFolder: (WordFolder) -> Unit,
) : RecyclerView.Adapter<FolderAdapter.RowHolder>() {

    private var folders: List<WordFolder> = emptyList()

    fun submitList(newFolders: List<WordFolder>) {
        folders = newFolders
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = folders.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val ctx = parent.context
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val padH = (8 * ctx.resources.displayMetrics.density).toInt()
            val padV = (12 * ctx.resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, padV)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            isClickable = true
            isFocusable = true
            val tv = android.util.TypedValue()
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            if (tv.resourceId != 0) background = ctx.getDrawable(tv.resourceId)
        }
        val name = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            textSize = 15f
        }
        val trailing = TextView(ctx).apply {
            textSize = 13f
        }
        row.addView(name)
        row.addView(trailing)
        return RowHolder(row, name, trailing)
    }

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        val ctx = holder.itemView.context
        val folder = folders[position]
        holder.name.text = folder.name
        val trailing = StringBuilder()
        if (folder.skipInbox) trailing.append(ctx.getString(R.string.folder_skip_badge)).append(" · ")
        trailing.append(ctx.getString(R.string.folder_word_count, folder.wordCount))
        holder.trailing.text = trailing.toString()
        holder.itemView.setOnClickListener { onOpenFolder(folder) }
        holder.itemView.setOnLongClickListener {
            onDeleteFolder(folder)
            true
        }
    }

    class RowHolder(
        itemView: View,
        val name: TextView,
        val trailing: TextView,
    ) : RecyclerView.ViewHolder(itemView)
}
