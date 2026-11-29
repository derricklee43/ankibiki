package com.derricklee.ankidict

import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.derricklee.ankidict.databinding.ActivityGoldDashboardBinding
import org.json.JSONObject

/**
 * Corpus quality scoreboard Fragment hosted inside a [TabHostFragment] back stack.
 */
class GoldDashboardFragment : Fragment() {

    private var _binding: ActivityGoldDashboardBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private val ioExecutor = AppIo.io

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        miningRepository = MiningRepository(requireContext())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityGoldDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.backButton.setOnClickListener { navigator?.pop() }
        loadStats()
    }

    override fun onResume() {
        super.onResume()
        loadStats()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun loadStats() {
        val appCtx = context?.applicationContext ?: return
        ioExecutor.execute {
            val stats = miningRepository.getDashboardStats()
            val record = runCatching {
                JSONObject(appCtx.assets.open("benchmark_record.json").bufferedReader().use { it.readText() })
            }.getOrNull()
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                renderStats(stats)
                renderRecord(record)
            }
        }
    }

    private fun renderStats(stats: MiningRepository.DashboardStats) {
        val b = _binding ?: return
        b.gateEvidenceText.text =
            getString(R.string.dashboard_gate_evidence, stats.correctionsApplied, GATE_CHECKPOINT_SAMPLES)
        b.gateProgress.max = GATE_CHECKPOINT_SAMPLES
        b.gateProgress.progress = stats.correctionsApplied.coerceAtMost(GATE_CHECKPOINT_SAMPLES)
        b.gateBreakdownText.text = getString(
            R.string.dashboard_gate_breakdown,
            stats.correctionsApplied, stats.correctionsRejected, stats.correctionsExcluded,
        )
        b.goldCountText.text = getString(R.string.dashboard_gold_count, stats.goldPhotos)
        b.effortText.text = getString(
            R.string.dashboard_effort, stats.goldUserEditedPhotos, stats.goldPhotos,
            stats.goldUntouchedPhotos,
        )
        b.corpusText.text = getString(R.string.dashboard_corpus, stats.totalPhotos, stats.keepPhotos)
        b.videoCorpusText.text = getString(R.string.dashboard_video_corpus, stats.videoSentences)
    }

    private fun renderRecord(record: JSONObject?) {
        val b = _binding ?: return
        val ctx = context ?: return
        val rows = b.benchmarkRows
        rows.removeAllViews()
        if (record == null) {
            rows.addView(label(ctx, getString(R.string.dashboard_record_missing)))
            return
        }
        fun pair(labelText: String, value: String) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(label(ctx, labelText, weight = 1f))
            row.addView(label(ctx, value, weight = 1f, bold = true))
            rows.addView(row)
        }
        pair(getString(R.string.dashboard_bench_gold_set), record.getInt("gold_fixture_photos").toString())
        pair(getString(R.string.dashboard_bench_sentence_exact), record.getString("sentence_exact"))
        pair(getString(R.string.dashboard_bench_segmentation), record.getString("segmentation_exact"))
        pair(getString(R.string.dashboard_bench_char_acc), record.getString("char_accuracy"))
        b.benchSourceText.text = getString(
            R.string.dashboard_bench_source, record.getString("recorded"), record.getString("source_doc"),
        )
        b.benchCaveatText.text = record.getString("caveat")
    }

    private fun label(ctx: android.content.Context, text: String, weight: Float = 0f, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = 13f
            if (bold) setTypeface(typeface, Typeface.BOLD)
            if (weight > 0f) layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
        }

    companion object {
        const val GATE_CHECKPOINT_SAMPLES = 200
    }
}
