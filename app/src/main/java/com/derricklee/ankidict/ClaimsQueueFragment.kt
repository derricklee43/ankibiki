package com.derricklee.ankidict

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.derricklee.ankidict.databinding.ActivityClaimsQueueBinding
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pending nameplate rulings queue Fragment hosted inside a [TabHostFragment] back stack.
 */
class ClaimsQueueFragment : Fragment() {

    private var _binding: ActivityClaimsQueueBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var miningPipelineRunner: MiningPipelineRunner
    private lateinit var dictionaryRepository: DictionaryRepository
    private lateinit var shinjitaiRepository: ShinjitaiRepository
    private lateinit var hskRepository: HskRepository
    private val ioExecutor = AppIo.io
    private val rulingExecutor = AppIo.pipeline
    private val rulingInProgress = AtomicBoolean(false)
    private lateinit var adapter: ClaimsQueueAdapter
    private val gateLexicon by lazy {
        runCatching { GateLexiconProvider.lexicon(requireContext().applicationContext) }.getOrNull()
    }

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = requireContext()
        miningRepository = MiningRepository(ctx)
        dictionaryRepository = DictionaryRepository(ctx)
        shinjitaiRepository = ShinjitaiRepository(ctx)
        hskRepository = HskRepository(ctx)
        miningPipelineRunner = MiningPipelineRunner.createDefault(
            context = ctx,
            miningRepository = miningRepository,
            dictionaryRepository = dictionaryRepository,
            shinjitaiRepository = shinjitaiRepository,
            hskRepository = hskRepository,
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityClaimsQueueBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = ClaimsQueueAdapter(
            onRule = { row, correct -> rule(row, correct) },
            onOpenPhoto = { row ->
                navigator?.push(
                    PhotoDetailFragment.newInstance(row.mediaStoreId, row.contentUri, row.dateAdded),
                )
            },
        )
        binding.claimsRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.claimsRecyclerView.adapter = adapter
        binding.backButton.setOnClickListener { navigator?.pop() }

        loadPending()
    }

    override fun onResume() {
        super.onResume()
        loadPending()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun loadPending() {
        ioExecutor.execute {
            val pending = miningRepository.pendingNameplateClaims()
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                adapter.submitList(pending, emptyMap())
                b.pendingCountText.text =
                    getString(R.string.claims_queue_pending_count, pending.size)
                b.emptyClaimsText.visibility = if (pending.isEmpty()) View.VISIBLE else View.GONE
            }
            val lex = gateLexicon
            if (lex == null || pending.none { it.contextSentence.isNotEmpty() }) return@execute
            val remainders: Map<Long, String> = pending.mapNotNull { row ->
                if (row.contextSentence.isEmpty()) return@mapNotNull null
                val remainder = runCatching {
                    NameplateInlineRule.suggestions(row.contextSentence, lex)
                        .firstOrNull { it.plate == row.text }?.remainder
                }.getOrNull()
                remainder?.let { row.claimId to it }
            }.toMap()
            val refreshed = miningRepository.pendingNameplateClaims()
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                adapter.submitList(refreshed, remainders)
            }
        }
    }

    private fun rule(row: MiningRepository.PendingNameplateClaim, correct: Boolean) {
        val appCtx = context?.applicationContext ?: return
        if (!rulingInProgress.compareAndSet(false, true)) return
        adapter.actionsEnabled = false
        rulingExecutor.execute {
            var failure: Exception? = null
            try {
                NameplateRuling.apply(
                    context = appCtx,
                    miningRepository = miningRepository,
                    miningPipelineRunner = miningPipelineRunner,
                    mediaStoreId = row.mediaStoreId,
                    claim = MiningRepository.NameplateClaim(row.claimId, row.text, row.contextSentence, null),
                    correct = correct,
                )
            } catch (e: Exception) {
                failure = e
            }
            activity?.runOnUiThread {
                rulingInProgress.set(false)
                val b = _binding ?: return@runOnUiThread
                val ctx = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                adapter.actionsEnabled = true
                if (failure != null) {
                    Toast.makeText(ctx, failure!!.message.orEmpty(), Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                Toast.makeText(
                    ctx,
                    getString(if (correct) R.string.nameplate_hidden_toast else R.string.nameplate_kept_toast),
                    Toast.LENGTH_SHORT,
                ).show()
                loadPending()
                UndoUi.maybeShow(b.root, miningRepository) { loadPending() }
            }
        }
    }
}
