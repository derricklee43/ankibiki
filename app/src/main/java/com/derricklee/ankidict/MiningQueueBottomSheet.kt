package com.derricklee.ankidict

import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.derricklee.ankidict.databinding.SheetMiningQueueBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator

/**
 * Live queue viewer bottom sheet (Q2a, docs/mining-progress-queue-design.md §4.2).
 * Subscribes to [MiningJobQueue] while displayed and unsubscribes automatically on dismiss.
 */
object MiningQueueBottomSheet {

    fun show(activity: AppCompatActivity): BottomSheetDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val dialog = BottomSheetDialog(activity)
        val binding = SheetMiningQueueBinding.inflate(activity.layoutInflater)
        dialog.setContentView(binding.root)

        binding.cancelAllButton.setOnClickListener {
            MiningJobQueue.cancelAll(activity)
        }
        binding.clearHistoryButton.setOnClickListener {
            MiningJobQueue.clearFinished()
        }

        val listener: (MiningQueueSnapshot) -> Unit = { snapshot ->
            if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                render(activity, binding, snapshot)
            }
        }

        dialog.setOnDismissListener {
            MiningJobQueue.removeListener(listener)
        }

        dialog.show()
        // Render synchronously first, then subscribe for subsequent live updates.
        render(activity, binding, MiningJobQueue.snapshot())
        MiningJobQueue.addListener(listener)
        return dialog
    }

    private fun render(
        activity: AppCompatActivity,
        binding: SheetMiningQueueBinding,
        snapshot: MiningQueueSnapshot,
    ) {
        val active = snapshot.active
        val queued = snapshot.queued
        val recent = snapshot.recentFinished
        val isEmpty = active == null && queued.isEmpty() && recent.isEmpty()

        binding.queueEmptyText.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.cancelAllButton.visibility = if (snapshot.isBusy) View.VISIBLE else View.GONE

        // Active section
        if (active != null) {
            binding.activeSection.visibility = View.VISIBLE
            binding.activeTitle.text = active.title
            binding.activeStage.text = active.progress.stageLabel.ifEmpty {
                activity.getString(R.string.mining_queue_section_active)
            }
            bindLinearProgress(binding.activeProgress, active.progress)
            binding.activeCancelButton.setOnClickListener {
                MiningJobQueue.cancel(activity, active.id)
            }
        } else {
            binding.activeSection.visibility = View.GONE
        }

        // Queued section
        if (queued.isNotEmpty()) {
            binding.queuedSection.visibility = View.VISIBLE
            binding.queuedHeader.text = activity.getString(R.string.mining_queue_section_queued, queued.size)
            binding.queuedListContainer.removeAllViews()
            val inflater = LayoutInflater.from(activity)
            for (job in queued) {
                val row = inflater.inflate(R.layout.item_mining_queue_row, binding.queuedListContainer, false)
                row.findViewById<TextView>(R.id.rowTitle).text = job.title
                row.findViewById<TextView>(R.id.rowSubtitle).text =
                    activity.getString(R.string.mining_queue_status_queued)
                row.findViewById<MaterialButton>(R.id.rowRetryButton).visibility = View.GONE
                val removeBtn = row.findViewById<ImageButton>(R.id.rowRemoveButton)
                removeBtn.visibility = View.VISIBLE
                removeBtn.setOnClickListener { MiningJobQueue.cancel(activity, job.id) }
                binding.queuedListContainer.addView(row)
            }
        } else {
            binding.queuedSection.visibility = View.GONE
            binding.queuedListContainer.removeAllViews()
        }

        // Recent finished / failed section
        if (recent.isNotEmpty()) {
            binding.recentSection.visibility = View.VISIBLE
            binding.recentListContainer.removeAllViews()
            val inflater = LayoutInflater.from(activity)
            val errorColor = MaterialColors.getColor(
                binding.root,
                com.google.android.material.R.attr.colorError,
                0xFFB00020.toInt(),
            )
            val normalSubColor = MaterialColors.getColor(
                binding.root,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                0xFF666666.toInt(),
            )
            for (job in recent) {
                val row = inflater.inflate(R.layout.item_mining_queue_row, binding.recentListContainer, false)
                row.findViewById<TextView>(R.id.rowTitle).text = job.title
                val subtitle = row.findViewById<TextView>(R.id.rowSubtitle)
                row.findViewById<ImageButton>(R.id.rowRemoveButton).visibility = View.GONE
                val retryBtn = row.findViewById<MaterialButton>(R.id.rowRetryButton)
                when (job.status) {
                    MiningJobStatus.SUCCEEDED -> {
                        val detail = job.resultSummary?.takeIf { it.isNotBlank() }
                        subtitle.text = if (detail != null) {
                            "${activity.getString(R.string.mining_queue_status_done)} · $detail"
                        } else {
                            activity.getString(R.string.mining_queue_status_done)
                        }
                        subtitle.setTextColor(normalSubColor)
                        retryBtn.visibility = View.GONE
                    }
                    MiningJobStatus.FAILED -> {
                        val err = job.errorMessage?.takeIf { it.isNotBlank() }
                        subtitle.text = if (err != null) {
                            "${activity.getString(R.string.mining_queue_status_failed)}: $err"
                        } else {
                            activity.getString(R.string.mining_queue_status_failed)
                        }
                        subtitle.setTextColor(errorColor)
                        retryBtn.visibility = View.VISIBLE
                        retryBtn.setOnClickListener { MiningJobQueue.retry(activity, job.id) }
                    }
                    MiningJobStatus.CANCELLED -> {
                        val detail = job.resultSummary?.takeIf { it.isNotBlank() }
                        subtitle.text = if (detail != null) {
                            "${activity.getString(R.string.mining_queue_status_cancelled)} · $detail"
                        } else {
                            activity.getString(R.string.mining_queue_status_cancelled)
                        }
                        subtitle.setTextColor(normalSubColor)
                        retryBtn.visibility = View.VISIBLE
                        retryBtn.setOnClickListener { MiningJobQueue.retry(activity, job.id) }
                    }
                    else -> {
                        subtitle.text = job.status.name
                        subtitle.setTextColor(normalSubColor)
                        retryBtn.visibility = View.GONE
                    }
                }
                binding.recentListContainer.addView(row)
            }
        } else {
            binding.recentSection.visibility = View.GONE
            binding.recentListContainer.removeAllViews()
        }
    }

    internal fun bindLinearProgress(indicator: LinearProgressIndicator, progress: MiningJobProgress) {
        if (progress.isDeterminate) {
            indicator.max = progress.total
            indicator.setProgressCompat(progress.completed.coerceIn(0, progress.total), true)
        } else {
            if (!indicator.isIndeterminate) {
                val prevVis = indicator.visibility
                indicator.visibility = View.INVISIBLE
                indicator.isIndeterminate = true
                indicator.visibility = prevVis
            }
        }
    }
}
