package com.derricklee.ankidict

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.derricklee.ankidict.databinding.ActivityUndoHistoryBinding
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Operation undo history Fragment hosted inside a [TabHostFragment] back stack.
 */
class UndoHistoryFragment : Fragment() {

    private var _binding: ActivityUndoHistoryBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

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
        _binding = ActivityUndoHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.backButton.setOnClickListener { navigator?.pop() }
        binding.historyNote.text = getString(R.string.undo_history_note, 50)
        loadEntries()
    }

    override fun onResume() {
        super.onResume()
        loadEntries()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun loadEntries() {
        AppIo.io.execute {
            val entries = miningRepository.recentUndos(limit = 20)
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                val ctx = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                b.historyContainer.removeAllViews()
                b.historyEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
                entries.forEachIndexed { index, entry ->
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, 12, 0, 12)
                    }
                    row.addView(TextView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        text = "${entry.label}\n${timeFormat.format(Date(entry.createdAt))}"
                        textSize = 14f
                    })
                    if (index == 0) {
                        row.addView(
                            MaterialButton(
                                ctx,
                                null,
                                com.google.android.material.R.attr.materialButtonOutlinedStyle,
                            ).apply {
                                text = ctx.getString(R.string.undo_action_label)
                                setOnClickListener {
                                    isEnabled = false
                                    AppIo.pipeline.execute {
                                        val outcome = UndoManager.undoLatest(miningRepository)
                                        activity?.runOnUiThread {
                                            val uiCtx = context ?: return@runOnUiThread
                                            if (!isAdded || _binding == null) return@runOnUiThread
                                            when (outcome) {
                                                UndoOutcome.UNDONE, UndoOutcome.NOTHING_LEFT -> loadEntries()
                                                else -> {
                                                    Toast.makeText(uiCtx, R.string.undo_guard_failed, Toast.LENGTH_LONG).show()
                                                    loadEntries()
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    }
                    b.historyContainer.addView(row)
                }
            }
        }
    }
}
