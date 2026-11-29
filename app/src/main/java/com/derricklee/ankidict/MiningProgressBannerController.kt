package com.derricklee.ankidict

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.derricklee.ankidict.databinding.ViewMiningProgressBannerBinding
import com.google.android.material.color.MaterialColors

/**
 * Reusable controller binding `view_mining_progress_banner.xml` to [MiningJobQueue]
 * (Q1a, docs/mining-progress-queue-design.md §4.1).
 *
 * Attach in `onCreate`, call [start] in `onStart`, and [stop] in `onStop`.
 */
class MiningProgressBannerController(
    private val activity: AppCompatActivity,
    private val binding: ViewMiningProgressBannerBinding,
    private val onSnapshot: (MiningQueueSnapshot) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoDismissRunnable: Runnable? = null
    private var lastAutoDismissSeq: Long = -1L
    private var subscribed = false

    private val listener: (MiningQueueSnapshot) -> Unit = { snapshot ->
        if (!activity.isFinishing && !activity.isDestroyed) {
            render(snapshot)
            onSnapshot(snapshot)
        }
    }

    init {
        binding.miningProgressBannerRoot.setOnClickListener {
            MiningQueueBottomSheet.show(activity)
        }
    }

    fun start() {
        if (subscribed) return
        subscribed = true
        MiningJobQueue.addListener(listener)
    }

    fun stop() {
        cancelAutoDismiss()
        if (!subscribed) return
        subscribed = false
        MiningJobQueue.removeListener(listener)
    }

    private fun render(snapshot: MiningQueueSnapshot) {
        val active = snapshot.active
        val queued = snapshot.queued

        if (active != null) {
            cancelAutoDismiss()
            applyNormalColors()
            binding.miningProgressBannerRoot.visibility = View.VISIBLE
            binding.bannerTitle.text = active.title
            binding.bannerSubtitle.text = active.progress.stageLabel.ifEmpty {
                activity.getString(R.string.mining_queue_section_active)
            }
            if (queued.isNotEmpty()) {
                binding.bannerQueueCount.visibility = View.VISIBLE
                binding.bannerQueueCount.text =
                    activity.getString(R.string.mining_queue_waiting_badge, queued.size)
            } else {
                binding.bannerQueueCount.visibility = View.GONE
            }
            binding.bannerProgress.visibility = View.VISIBLE
            MiningQueueBottomSheet.bindLinearProgress(binding.bannerProgress, active.progress)
            binding.bannerActionButton.contentDescription =
                activity.getString(R.string.mining_queue_cancel)
            binding.bannerActionButton.setOnClickListener {
                if (queued.isEmpty()) {
                    MiningJobQueue.cancel(activity, active.id)
                } else {
                    MiningQueueBottomSheet.show(activity)
                }
            }
            return
        }

        if (queued.isNotEmpty()) {
            cancelAutoDismiss()
            applyNormalColors()
            binding.miningProgressBannerRoot.visibility = View.VISIBLE
            binding.bannerTitle.text = queued.first().title
            binding.bannerSubtitle.text = activity.getString(R.string.mining_queue_status_queued)
            val rest = queued.size - 1
            if (rest > 0) {
                binding.bannerQueueCount.visibility = View.VISIBLE
                binding.bannerQueueCount.text =
                    activity.getString(R.string.mining_queue_waiting_badge, rest)
            } else {
                binding.bannerQueueCount.visibility = View.GONE
            }
            binding.bannerProgress.visibility = View.VISIBLE
            MiningQueueBottomSheet.bindLinearProgress(binding.bannerProgress, MiningJobProgress())
            binding.bannerActionButton.contentDescription =
                activity.getString(R.string.mining_queue_cancel)
            binding.bannerActionButton.setOnClickListener {
                MiningQueueBottomSheet.show(activity)
            }
            return
        }

        // Idle: check whether we should show a failed or recent completion summary banner.
        if (snapshot.bannerDismissed || snapshot.recentFinished.isEmpty()) {
            cancelAutoDismiss()
            binding.miningProgressBannerRoot.visibility = View.GONE
            return
        }

        binding.bannerQueueCount.visibility = View.GONE
        binding.bannerProgress.visibility = View.GONE
        binding.bannerActionButton.contentDescription =
            activity.getString(R.string.mining_queue_close_banner)
        binding.bannerActionButton.setOnClickListener {
            MiningJobQueue.dismissBanner()
        }

        if (snapshot.hasFailed) {
            // Failures stay visible until tapped or explicitly dismissed (design §4.1).
            cancelAutoDismiss()
            applyErrorColors()
            binding.miningProgressBannerRoot.visibility = View.VISIBLE
            binding.bannerTitle.text =
                activity.getString(R.string.mining_queue_banner_failed, snapshot.failedCount)
            val newestFailed = snapshot.recentFinished.firstOrNull { it.status == MiningJobStatus.FAILED }
            binding.bannerSubtitle.text = listOfNotNull(
                newestFailed?.title,
                newestFailed?.errorMessage?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
        } else {
            applyNormalColors()
            binding.miningProgressBannerRoot.visibility = View.VISIBLE
            val newest = snapshot.recentFinished.first()
            if (newest.status == MiningJobStatus.CANCELLED) {
                binding.bannerTitle.text =
                    activity.getString(R.string.mining_queue_banner_cancelled, newest.title)
                binding.bannerSubtitle.text = newest.resultSummary.orEmpty()
            } else {
                binding.bannerTitle.text =
                    activity.getString(R.string.mining_queue_banner_done, newest.title)
                binding.bannerSubtitle.text = newest.resultSummary.orEmpty()
            }
            scheduleAutoDismiss(snapshot.finishedSeq)
        }
    }

    private fun applyNormalColors() {
        val root = binding.miningProgressBannerRoot
        val bg = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            0xFFF0E6E9.toInt(),
        )
        val fg = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorOnSurface,
            0xFF1F1A1D.toInt(),
        )
        val fgSub = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            0xFF4F444A.toInt(),
        )
        root.setBackgroundColor(bg)
        binding.bannerTitle.setTextColor(fg)
        binding.bannerSubtitle.setTextColor(fgSub)
        binding.bannerActionButton.setColorFilter(fgSub)
    }

    private fun applyErrorColors() {
        val root = binding.miningProgressBannerRoot
        val bg = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorErrorContainer,
            0xFFFFDAD6.toInt(),
        )
        val fg = MaterialColors.getColor(
            root,
            com.google.android.material.R.attr.colorOnErrorContainer,
            0xFF410002.toInt(),
        )
        root.setBackgroundColor(bg)
        binding.bannerTitle.setTextColor(fg)
        binding.bannerSubtitle.setTextColor(fg)
        binding.bannerActionButton.setColorFilter(fg)
    }

    private fun scheduleAutoDismiss(seq: Long) {
        if (lastAutoDismissSeq == seq && autoDismissRunnable != null) return
        cancelAutoDismiss()
        lastAutoDismissSeq = seq
        val r = Runnable {
            autoDismissRunnable = null
            val cur = MiningJobQueue.snapshot()
            if (!cur.isBusy && !cur.hasFailed && cur.finishedSeq == seq) {
                MiningJobQueue.dismissBanner()
            }
        }
        autoDismissRunnable = r
        mainHandler.postDelayed(r, AUTO_DISMISS_MS)
    }

    private fun cancelAutoDismiss() {
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
    }

    companion object {
        private const val AUTO_DISMISS_MS = 4_000L
    }
}
