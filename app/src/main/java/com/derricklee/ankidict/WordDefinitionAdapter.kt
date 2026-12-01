package com.derricklee.ankidict

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ItemWordDefinitionRowBinding
import com.google.android.material.color.MaterialColors

/**
 * Words (definition) tab & Folder detail list: one row per canonical item, reading + meaning,
 * sorted by [ItemOrdering].
 *
 * When [showAnkiDecksColumn] is true (Folder View), the 3rd column displays the word's Anki
 * deck name(s) instead of occurrence frequency, and rows support optional multi-select checkboxes.
 */
class WordDefinitionAdapter(
    private val showAnkiDecksColumn: Boolean = false,
    private val onRowLongClick: ((WordDefinitionRow) -> Boolean)? = null,
    private val onRowClick: (WordDefinitionRow) -> Unit,
) : RecyclerView.Adapter<WordDefinitionAdapter.ViewHolder>() {

    private var items: List<WordDefinitionRow> = emptyList()
    private var isSelectionMode: Boolean = false
    private var selectedKeys: Set<CanonicalItemKey> = emptySet()

    fun submitList(newItems: List<WordDefinitionRow>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun setSelectionState(selectionMode: Boolean, selected: Set<CanonicalItemKey>) {
        isSelectionMode = selectionMode
        selectedKeys = selected
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemWordDefinitionRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemWordDefinitionRowBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(row: WordDefinitionRow) {
            binding.selectCheckBox.visibility = if (isSelectionMode) View.VISIBLE else View.GONE
            if (isSelectionMode) {
                binding.selectCheckBox.isChecked = row.canonicalKey() in selectedKeys
            }

            binding.expressionText.text = row.expression
            binding.kanaText.text = row.kana?.takeIf { it.isNotBlank() } ?: "—"
            binding.meaningText.text = row.meaning.takeIf { it.isNotBlank() } ?: "—"

            if (showAnkiDecksColumn) {
                binding.frequencyText.maxLines = 2
                if (row.ankiDeckNames.isNotEmpty()) {
                    binding.frequencyText.text = row.ankiDeckNames.joinToString("\n")
                    binding.frequencyText.setTextColor(
                        MaterialColors.getColor(
                            binding.frequencyText,
                            com.google.android.material.R.attr.colorPrimary,
                            0xFFFFADE5.toInt(),
                        ),
                    )
                } else {
                    binding.frequencyText.text = "—"
                    binding.frequencyText.setTextColor(0xFF888888.toInt())
                }
            } else {
                binding.frequencyText.maxLines = 1
                binding.frequencyText.text = row.formatFrequencyColumn()
                binding.frequencyText.setTextColor(
                    MaterialColors.getColor(
                        binding.frequencyText,
                        com.google.android.material.R.attr.colorOnSurface,
                        0xFFEAE0E3.toInt(),
                    ),
                )
            }

            val tag = row.languageTag.takeIf { it != LanguageTag.NA } ?: LanguageTag.JAPANESE
            TextLocales.apply(binding.expressionText, tag)
            binding.root.setOnClickListener { onRowClick(row) }
            binding.root.setOnLongClickListener {
                onRowLongClick?.invoke(row) ?: false
            }
        }
    }
}
