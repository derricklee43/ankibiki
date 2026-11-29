# Mining Progress Bar & Job Queue — Design Proposal

**STATUS: IMPLEMENTED (2026-11-28) — Ruled Q1a / Q2a / Q3a / Q4a / Q5a.**
Addresses roadmap item #2 (*Resumable scan progress / cancel / retry UI*, `docs/roadmap.md:81-84`) and extends it uniformly to Stremio episode extraction and photo scanning.

---

## 1. Is mining currently sequential or parallel?

**Strictly sequential — 1 thread, 1 job at a time, 1 item at a time — by deliberate design.**

### Grounded facts in live code

1. **Process-wide serial execution lane (`AppIo.kt:35`):**
   ```kotlin
   val pipeline: ExecutorService = lane(1, 1, 0, "pipeline")
   ```
   Every corpus-mutating operation across the entire app runs on this single thread via a FIFO `LinkedBlockingQueue`:
   - Photo scanning (`MainActivity.runPhotoScan`, `MainActivity.kt:68, 738`)
   - Stremio episode extraction & deletion (`StremioEpisodesActivity.kt:417, 471`)
   - User-dictionary retroactive reparse (`UserDictionaryController.kt:198`)
   - Photo rescans, sentence edits, nameplate rulings, Undo, and lazy video slicing (`PhotoDetailActivity`, `TextEditorActivity`, `ClaimsQueueActivity`, `UndoUi`, `SentenceDetailActivity.kt:543`)
2. **Sequential inside each batch:**
   - **Photo scan (`MiningPipelineRunner.runScanBatch`, `MiningPipelineRunner.kt:32-74`):** Sorts up to `batchSize = 25` unprocessed photos chronologically (`dateAdded ASC`) and processes them in a plain `for (candidate in orderedCandidates)` loop — decode bitmap → ML Kit tag → OCR → optional Cloud Vision gate → parse → DB upsert → `bitmap.recycle()`.
   - **Stremio extraction (`StremioEpisodesActivity.kt:430-436`, `StremioExtractionEngine.kt:189-207`):** Loops `for (episode in targets)` one episode at a time, and within each episode processes subtitle cues sequentially in chunks of `CUE_BATCH = 50` (each batch runs Kuromoji/Anki planning outside any transaction, then commits a sub-millisecond SQLite transaction).

### Why it is sequential (and the one real contention bug today)

- **SQLite non-WAL single-writer constraint:** WAL is intentionally kept OFF so file-copy backups (`backup_bundle.py`, `adb pull`) never miss uncheckpointed `-wal` pages (`StremioExtractionEngine.kt:184-186`). Concurrent SQLite writers would contend on `SQLITE_BUSY` and break cross-view undo LIFO ordering.
- **Peak memory & external rate limits:** Processing one photo at a time bounds full-res `Bitmap` allocation (recycled in `finally`), avoids spiking Cloud Vision / Jimaku / Stremio addon requests, and keeps AnkiDroid ContentProvider IPC predictable.
- **Hidden contention hazard today:** Because `SentenceDetailActivity.fetchVideoSlice` (`SentenceDetailActivity.kt:543`) and `UndoUi` (`UndoUi.kt:27`) ALSO share `AppIo.pipeline`, queuing a 5-episode Stremio extraction currently **blocks** lazy video screenshot/audio slicing and Undo clicks until the entire 5-episode loop finishes!
- **Could mining safely parallelize anything?**
  - **SQLite commits must stay strictly serial.**
  - **Optional Phase-2 pipelining:** Network I/O (subtitle downloads, Cloud Vision HTTP calls) and pure CPU analysis (`CorpusInsertion.analyzeCandidates`) *can* safely run ahead on 1–2 worker threads while feeding the single serial DB writer — biggest win for multi-photo Cloud Vision scans (where HTTP RTT dominates), modest win for Stremio (where Kuromoji + AnkiDroid IPC per episode takes ~3–6s vs ~0.5s subtitle download).
  - **Recommended:** Keep mining execution **sequential (1 job at a time)** for Phase 1 so progress, cancellation, and error handling are deterministic, **AND move `VideoSliceService` off `AppIo.pipeline`** onto its own `AppIo.media` lane (since video slicing writes only cache files / `saved_video_clips`, never competing with photo/episode extraction).

---

## 2. Current UX gaps (grounded in live code)

| Gap | Where it happens today | Impact |
| --- | --- | --- |
| **No determinate progress** | `MainActivity.kt:735-736` sets button text to `"スキャン中…"`; `StremioEpisodesActivity.kt:416` shows one Toast `"queuing N episodes…"` | No `X / N` count, no progress bar, no indication whether a job is fetching subtitles, running OCR, or inserting words. |
| **Activity-local busy flag** | `StremioEpisodesActivity.kt:51` (`@Volatile private var working = false`) + `MainActivity.kt:735` (`scanButton.isEnabled = false`) | Backing out of `StremioEpisodesActivity` and reopening it resets `working = false`; rotating `MainActivity` loses the `"スキャン中…"` state even though work is still running on `AppIo.pipeline`. |
| **Monolithic multi-episode runnable** | `StremioEpisodesActivity.kt:417-442` submits ONE Runnable looping over all selected episodes | Cannot enqueue episodes from Show B while Show A is mining; cannot cancel an upcoming episode; Undo/rescan cannot interleave between episodes. |
| **No cross-screen visibility** | Progress text only exists on `StremioEpisodesActivity.statusLine` | While browsing `出現` or `辞書`, there is zero sign that mining is running, how many jobs remain, or whether one failed. |
| **No cancel or 1-tap retry** | Neither `MiningPipelineRunner.runScanBatch` nor `StremioExtractionEngine.runJob` accepts a cancellation check | Accidental 10-episode extraction cannot be stopped; failed episodes require scrolling back to the show/episode list and re-selecting them. |
| **Unused `QUEUED` ledger status** | `StremioLedgerStatus.QUEUED` (`StremioWrites.kt:38`) is defined but never written | Queued episodes show no status until `FETCHING` starts. |

---

## 3. Proposed Architecture: Process-Wide `MiningJobQueue`

Consistent with `AppIo.kt`'s zero-new-dependencies rule (`java.util.concurrent` + `Handler(Looper.getMainLooper())`, no Coroutines/WorkManager dependency required).

### 3.1 Job model (`MiningQueue.kt` — pure JVM-testable state machine)

Every long-running mining task is represented as an individual immutable `MiningJob`:

```kotlin
enum class MiningJobKind {
    PHOTO_SCAN,
    STREMIO_EPISODE,
    USER_WORD_REPARSE, // optional hook-in later
}

enum class MiningJobStatus {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

data class MiningJobProgress(
    val completed: Int = 0,
    val total: Int = 0,          // 0 = indeterminate (e.g. discovering / fetching)
    val stageLabel: String = "", // e.g. "字幕を取得中…", "解析中 150/396", "OCR 8/25"
)

data class MiningJob(
    val id: String,              // e.g. "ep:tt9335498:1:5" or "photo-scan:<ts>"
    val kind: MiningJobKind,
    val title: String,           // e.g. "Demon Slayer · S1E5" or "写真スキャン"
    val status: MiningJobStatus,
    val progress: MiningJobProgress = MiningJobProgress(),
    val resultSummary: String? = null, // e.g. "396件 · 867語" or "12枚保存 · 84件抽出"
    val errorMessage: String? = null,
    val enqueuedAt: Long,
    val finishedAt: Long? = null,
    val payload: MiningJobPayload, // PhotoScanPayload | StremioEpisodePayload
)

data class MiningQueueSnapshot(
    val active: MiningJob?,
    val queued: List<MiningJob>,
    val recentFinished: List<MiningJob>, // bounded ring buffer (newest 20)
) {
    val isBusy: Boolean get() = active != null || queued.isNotEmpty()
    val pendingCount: Int get() = (if (active != null) 1 else 0) + queued.size
}
```

### 3.2 Key queue behaviors

1. **One job per Stremio episode (not one runnable per batch):**
   - Selecting 5 episodes in `StremioEpisodesActivity` enqueues 5 separate `STREMIO_EPISODE` jobs in order.
   - Immediately writes `stremio_ledger.status = 'queued'` for each enqueued episode (so the episode list shows `"queued"` right away).
   - **Deduplication:** Enqueuing an episode (`videoId`) that is already `QUEUED` or `RUNNING` is a no-op (prevents duplicate runs if the user navigates back and taps Extract again). Same for `PHOTO_SCAN` — at most one photo-scan job is active/queued at once.
   - **Cross-show queueing:** Because the queue is process-wide (no Activity-local `working` lock!), you can queue 3 episodes from Show A, navigate to Show B, and append 2 more episodes to the same queue!
2. **Thread & repository lifetime safety:**
   - `MiningJobQueue` runs jobs via `MiningPipelineHolder.of(applicationContext)` (whose `MiningRepository` lives for the process lifetime — never tied to an Activity that can be destroyed on rotation or back navigation, avoiding the `IllegalStateException` hazard noted in `user-dictionary-reparse-design.md:108-118`).
   - Each job is submitted as its own task onto `AppIo.pipeline` (FIFO), so an urgent single-step Undo or nameplate ruling enqueued onto `AppIo.pipeline` runs between episodes instead of waiting for all 10 episodes to finish.
   - *(Optional separate lane)*: Move `VideoSliceService` (`SentenceDetailActivity.fetchVideoSlice`) to a dedicated 1-thread `AppIo.media` lane so previewing screenshots/audio is never blocked by a running mining queue.
3. **Cooperative, atomic cancellation (never half-committed):**
   - **Queued job:** Removed from `queued` immediately, marked `CANCELLED`, and its `stremio_ledger` row (if still `queued`) is cleared so the episode returns to its prior state.
   - **Running `PHOTO_SCAN`:** Checks `isCancelled()` at the start of every photo in `MiningPipelineRunner.runScanBatch`. Already-processed photos remain validly saved in `scraped_photos`; remaining photos stay unprocessed and will be picked up automatically on the next scan.
   - **Running `STREMIO_EPISODE`:** Checks `isCancelled()` after subtitle fetch, after subtitle parse, and before each `CUE_BATCH` (50 cues). If cancelled mid-episode after `docId` was created, cleans up that doc's partial occurrences (`deleteStremioOccurrencesForDoc(docId)`) and marks the job `CANCELLED` (not `MINED`) so the inbox never sees half an episode.
4. **1-tap Retry:**
   - Any `FAILED` or `CANCELLED` job in `recentFinished` carries its immutable `MiningJobPayload` (`videoId`, `metaType`, `baseId`, `showName`, `episodeTitle` or `PhotoScanPayload`), so tapping **再試行** simply re-enqueues a fresh job with zero re-selection.
5. **Process-kill / cold-start resilience (zero schema change):**
   - `stremio_ledger` already persists `queued` / `fetching` / `parsing` / `failed`. If the OS kills the process mid-run, on next app launch any ledger rows left in `fetching` / `parsing` / `queued` can be marked `failed ("interrupted")` (or optionally auto-resumed — see **Q4**) so they never sit permanently stuck as `"in progress…"`.
6. **Backward-compatible progress hooks:**
   - `MiningPipelineRunner.runScanBatch(onProgress = {}, isCancelled = { false })`
   - `StremioExtractionEngine.runJob(..., onProgress = {}, isCancelled = { false })`
   - Default arguments keep every existing call site and test 100% unchanged!

---

## 4. UI Design

### 4.1 Persistent Compact Progress Banner (`MiningProgressBarView`)

A small reusable view included in `MainActivity` (docked cleanly right above `BottomNavigationView`) and optionally in `StremioConsoleActivity` / `StremioEpisodesActivity` (**Q1**):

```
┌──────────────────────────────────────────────────────────┐
│ Demon Slayer · S1E5  解析中 150/396      [+3 待機]  [✕] │
│ █████████████░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░░ │
└──────────────────────────────────────────────────────────┘
```

- **Visibility:** `GONE` when idle (zero visual clutter when nothing is mining).
- **Progress bar:** `LinearProgressIndicator` — indeterminate during discovery/network fetch (`total == 0`), smooth determinate (`completed / total`) during OCR (`8 / 25 枚`) and cue insertion (`150 / 396 行`).
- **Tapping the banner:** Opens the **Mining Queue Sheet** (`MiningQueueBottomSheet` or `MiningQueueActivity`, **Q2**).
- **Quick cancel (`✕`)** on the banner or inside the queue sheet cancels the active job (or opens the queue sheet if multiple jobs are queued so the user can pick what to cancel).
- **Completion / failure state:** When the queue drains:
  - If all jobs succeeded: briefly shows summary (e.g., `完了: 3件`) or auto-dismisses after a few seconds and refreshes the active screen (`refreshMiningDashboard()` / `loadEpisodes()`).
  - If any job failed: stays visible with an error tint (`失敗 1件 — タップして確認`) until tapped or dismissed, so failures are never silently lost in a fleeting Toast.

### 4.2 Mining Queue Sheet (`MiningQueueBottomSheet`)

Opened by tapping the progress banner (and optionally from a compact queue icon when failed/recent items exist):

1. **実行中 (Active):**
   - Job title (`Demon Slayer · S1E5` / `写真スキャン`)
   - Live stage text (`字幕を取得中…` → `解析中 150 / 396`) + determinate `LinearProgressIndicator`
   - **`キャンセル`** button
2. **待機中 (Queued — N 件):**
   - Ordered FIFO list of upcoming jobs (`Demon Slayer · S1E6`, `Banana Fish · S1E3`, `写真スキャン`, …)
   - Per-row **`✕`** remove button + header **`すべてキャンセル`** action
3. **最近の履歴 (Recent finished / failed):**
   - Shows completed jobs (`✓ 完了 · 396件 / 867語`) and failed/cancelled jobs (`⚠ 失敗: no jpn subtitles…`)
   - **`再試行`** button on every failed/cancelled row
   - **`履歴をクリア`** button to clear finished entries

### 4.3 Live Screen Integrations

- **`StremioEpisodesActivity`:**
  - Removes `@Volatile private var working = false` — you can always select more episodes and tap `選択を抽出` to append them to the queue.
  - Subscribes to `MiningJobQueue` in `onStart`/`onStop` (automatically unsubscribes on teardown): updates episode row status chips live (`queued` → `fetching…` → `parsing 150/396` → `mined 396 cues`) and refreshes `ledgerByEpisode` as each episode finishes.
- **`MainActivity` (Mining tab):**
  - `スキャン` button enqueues a `PHOTO_SCAN` job onto `MiningJobQueue` (disabled only while a `PHOTO_SCAN` job is queued/running; restores automatically on rotation or tab switch).
  - Refreshes `refreshMiningDashboard()` automatically whenever any `PHOTO_SCAN` or `STREMIO_EPISODE` job completes!

---

## 5. Schema, backup, and testing impact

- **Schema version:** Stays at **v17** — zero migrations, zero changes to `backup_bundle.py` or `RecoveryManager`. (`stremio_ledger` already has `queued`/`fetching`/`parsing`/`mined`/`failed` + `error`.)
- **Pure-JVM unit tests (`MiningQueueTest.kt`):**
  - FIFO execution order, per-key deduplication (duplicate episode / duplicate photo scan ignored while active or queued).
  - Cooperative cancellation of both queued and mid-flight running jobs (verifies mid-flight cancellation stops at the next photo / cue batch and never marks `MINED`).
  - Retry re-enqueues failed/cancelled job with original payload.
  - Snapshot state transitions (`QUEUED -> RUNNING (progress updates) -> SUCCEEDED / FAILED / CANCELLED`) and ring-buffer pruning.
- **Instrumented SQLite test:**
  - Mid-episode cancellation cleans up partial doc occurrences (`deleteStremioOccurrencesForDoc`) and leaves `stremio_ledger` non-`MINED` while preserving already-mined episodes and photos.

---

## 6. Open decisions for user ruling (Q1–Q5)

1. **Q1 — Where should the compact progress bar appear?**
   - **Q1a (Recommended):** Docked above the bottom nav bar in `MainActivity` (visible across 引き / 採掘 / 辞書) **and** at the top/bottom of `StremioConsoleActivity` & `StremioEpisodesActivity`.
   - **Q1b:** Only on the `採掘` tab and `StremioEpisodesActivity`.
2. **Q2 — Queue viewer surface:**
   - **Q2a (Recommended):** `BottomSheetDialog` opened by tapping the progress bar (stays over whatever screen you're on, quick glance + cancel/retry).
   - **Q2b:** Full-screen `MiningQueueActivity` (also reachable from the hamburger menu).
3. **Q3 — Execution concurrency:**
   - **Q3a (Recommended):** Keep mining strictly **sequential** (1 job at a time) for deterministic progress/cancel/SQLite safety, **and** move lazy video slicing (`VideoSliceService`) onto its own `AppIo.media` lane so slicing screenshots/audio never waits behind queued episode mining.
   - **Q3b:** Also add Phase-2 pipelining (prefetch next episode's subtitle / run OCR ahead on 2 workers while serializing DB writes).
4. **Q4 — Cold-start recovery after OS process kill:**
   - **Q4a (Recommended):** Mark any `stremio_ledger` rows left in `queued`/`fetching`/`parsing` as `failed ("interrupted")` on startup so you can 1-tap Retry in the queue (never surprises you with unexpected network traffic on app launch).
   - **Q4b:** Automatically resume `queued` episodes on startup.
5. **Q5 — Include `USER_WORD_REPARSE` in the queue banner too?**
   - **Q5a (Recommended):** Phase 1 covers **Photo Scan + Stremio Episodes**; optionally wire `UserDictionaryReparse` into the same banner in a follow-up if needed.
   - **Q5b:** Include `UserDictionaryReparse` in Phase 1 as well.
