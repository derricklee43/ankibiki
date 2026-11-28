# Episode Transcript View & Surrounding-Line Context — Design Doc

**STATUS: RULED 2026-11-28 (D1a / D2a / D3b / D4a / D5a). PHASE 1 & PHASE 2 IMPLEMENTED 2026-11-28 (`EpisodeTranscript.kt`, `StremioEpisodeTranscriptActivity.kt`, `SentenceContextActivity.kt`, `loadEpisodeTranscript` + `findVideoCueContext(..., cueId)` in `StremioWrites.kt`, D1a tap routing in `StremioEpisodesActivity.kt`, `前後の文` entry in `SentenceDetailActivity.kt`).**
Design for the feature request: *"Clicking on a mined episode should open a new view that has each sentence laid out in chronological order (phase two would have separate view to view next and previous lines)."*

---

## 1. Feasibility: Is it doable with the information we have saved today?

**Yes — 100% doable today for both Phase 1 and Phase 2, with zero DB schema migration and zero re-mining of existing episodes.**

Everything required is already persisted in `mining.db` (schema v17) by `StremioExtractionEngine.runJob`:

| Needed data | Already stored? | Exact table / column in `mining.db` |
| --- | --- | --- |
| Every subtitle line of a mined episode (including lines with 0 extracted words) | **Yes** | `stremio_cues (id, doc_id, start_ms, end_ms, text)` with index `idx_stremio_cues_doc(doc_id, start_ms)` (`MiningRepository.kt:571-585`) |
| Exact chronological timestamps | **Yes** | `stremio_cues.start_ms`, `stremio_cues.end_ms` (already loaded in order by `loadStremioCues`, `StremioWrites.kt:399-407`) |
| Active mined document per episode | **Yes** | `stremio_ledger (video_id, generation, status, doc_id, cue_count)` + `media_refs (id, kind='video_cues', ref_int=doc_id, active=1, attrs_json)` (`MiningRepository.kt:329-344, 588-599`) |
| Episode metadata (show name, episode title, subtitle release name) | **Yes** | `media_refs.attrs_json` (`series`, `title`, `video_id`, `generation`) + `stremio_cue_documents.subtitle_name` (`StremioExtractionEngine.kt:147-159`) |
| Per-sentence extracted words & triage state (unseen / seen / deleted, word visibility) | **Yes** | `item_occurrences (media_id, sentence, state, ...)` joined to `extracted_items (visibility_state, is_hidden)` |
| Whether a sentence has a permanently saved video clip | **Yes** | `saved_video_clips (media_id, sentence, ...)` |
| Episode language (`JAPANESE` / `CHINESE`) | **Yes** | `stremio_settings.subtitle_lang` via `StremioExtractionEngine.tagForLang(...)` (and `item_occurrences.language_tag`) |

### What is NOT saved today (and why it does not block either phase)

1. **No `cue_id` foreign key on `item_occurrences`:**
   `item_occurrences` links to a cue via `(media_id, sentence)` text equality rather than `stremio_cues.id`. If an episode contains the exact same short line twice (e.g., `何？` at `02:14` and `18:40`), both rows appear chronologically in `stremio_cues`, but they share the same word-occurrence rows and `findVideoCueContext(mediaId, sentence)` currently returns the first match (`ORDER BY start_ms LIMIT 1`, `StremioWrites.kt:462-468`).
   - **Fix without schema changes:** Pass the tapped cue's `stremio_cues.id` (or `start_ms`) as an optional Intent extra when opening `SentenceDetailActivity` from the Episode View (and from Phase 2 context navigation). `findVideoCueContext` uses that `cueId` when supplied and falls back to `ORDER BY start_ms LIMIT 1` when opened from word-centric screens.
2. **No ASS speaker (`Name`) or `Style` column on `stremio_cues`:**
   `SubtitleParser.parseAss` (`SubtitleParser.kt:171-212`) parses `Start`, `End`, and `Text` only, discarding speaker names and ASS styles (e.g. `Signs` vs `Default`). So Phase 1 shows timestamp + cleaned text (not speaker tags, and ASS signs/lyrics mined as `Dialogue:` rows will appear chronologically alongside dialogue).
3. **Soft-deleted sentences remain in `stremio_cues`:**
   `SentenceDetailActivity.deleteSentence` soft-deletes `item_occurrences` (`state = 'DELETED'`) without removing the `stremio_cues` row (so cross-view undo stays lossless). This is actually a *benefit* for chronological context: the transcript never loses surrounding lines, and we can easily distinguish soft-deleted sentences (`deletedOccCount > 0 && liveOccCount == 0`) to style or filter them.

---

## 2. Current state & problem statement (grounded in live code)

- **Episode list (`StremioEpisodesActivity.kt:503-551`):**
  - Displays each episode of a show with a checkbox (`episodeCheck`), `S#E# title`, and ledger status (`mined N cues`, `watched`, `failed: ...`).
  - **Live tap behavior (`StremioEpisodesActivity.kt:540-549`):** Tapping anywhere on an episode row calls `holder.check.toggle()` (user ruling 2026-11-26), and long-pressing opens per-episode settings (`showSettings`). There is currently **no way** to open a mined episode and browse its sentences in order.
- **Word / occurrence entry points (`ExtractedListActivity.kt`, `WordGrammarDetailActivity.kt`):**
  - Mined video sentences are only reachable today by encountering a word in the inbox (`出現`), the dictionary (`辞書`), or a saved video clip — always out of episode order and without seeing what was said right before or after.
- **Single sentence view (`SentenceDetailActivity.kt`):**
  - Already supports video-backed sentences end-to-end: provenance header (`series · SxEy · title`), word/grammar chips (tapping opens `WordGrammarDetailActivity`), word editor (`編集`), soft delete (`文を削除`), and lazy video screenshot + audio slicing (`動画から画像・音声を取得`, `保存`, `調整`).
  - Has no awareness of preceding or following lines in the episode.

---

## 3. Phase 1 — Chronological Episode Transcript View

### 3.1 Entry point & resolving the `StremioEpisodesActivity` tap conflict

In `StremioEpisodesActivity.kt:540-545`, whole-row click currently toggles the selection checkbox. Making a mined episode openable creates a direct interaction decision (**D1**):

- **Recommended (D1a — split checkbox vs row body for mined episodes):**
  - Tapping the `CheckBox` (with a comfortable ~44dp hit area) always toggles selection for batch Extract / Delete, on both mined and unmined episodes.
  - Tapping the row body of a **mined** episode (`ledger?.status == StremioLedgerStatus.MINED && ledger.docId != null`) opens `StremioEpisodeTranscriptActivity`.
  - Tapping the row body of an **unmined / failed** episode still toggles its checkbox (nothing to open yet).
  - Add a subtle trailing chevron (`›`) on mined rows so openability is immediately obvious.
  - Long-press continues to open `showSettings(scopeKey = ep.episodeId)` (settings, probe/slice, delete episode).
- **Alternative (D1b — explicit open button):** Keep whole-row tap toggling the checkbox and place a compact `開く` / `›` button on the right of mined rows.

*(Secondary entry point worth noting for free: on `WordGrammarDetailActivity`'s `動画ソース` section (`WordGrammarDetailActivity.kt:440-475`), rows currently jump to the first matched sentence; leaving that untouched in Phase 1 keeps scope tight.)*

### 3.2 New Activity: `StremioEpisodeTranscriptActivity`

**Intent contract:**
```kotlin
StremioEpisodeTranscriptActivity.newIntent(
    context: Context,
    videoId: String,
    docId: Long,
    showName: String,
    episodeTitle: String,
)
```
On launch, resolves the active `media_refs.id` (`kind = 'video_cues' AND ref_int = docId AND active = 1`) and `LanguageTag` (`stremio_settings` via `tagForLang`, falling back to `JAPANESE`). If the episode was re-mined to a newer `doc_id`, falls back cleanly to the latest active `doc_id` for `videoId` so stale intents never open an empty screen.

### 3.3 Read query & data model (single fast `AppIo.io` load)

Add a pure query extension in `StremioWrites.kt` (or `MiningQueries.kt`):

```kotlin
data class EpisodeTranscriptLine(
    val cueId: Long,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val unseenWordCount: Int,   // UNSEEN occurrences of ACTIVE non-hidden items
    val liveWordCount: Int,     // UNSEEN + SEEN occurrences (any visibility)
    val deletedWordCount: Int,  // DELETED occurrences (detects soft-deleted sentences)
    val hasSavedClip: Boolean,  // row exists in saved_video_clips for (mediaId, text)
)
```

**SQL strategy (two small queries or one grouped aggregate, sub-10ms for ~500 cues):**
1. Fetch all cues for `docId`:
   ```sql
   SELECT id, start_ms, end_ms, text
   FROM stremio_cues
   WHERE doc_id = ?
   ORDER BY start_ms ASC, end_ms ASC, id ASC
   ```
2. Fetch per-sentence occurrence summary for `mediaId` in ONE grouped query (avoids correlated subqueries per cue):
   ```sql
   SELECT o.sentence,
          SUM(CASE WHEN o.state = 'UNSEEN' AND i.visibility_state = 'ACTIVE' AND i.is_hidden = 0 THEN 1 ELSE 0 END) AS unseen_active,
          SUM(CASE WHEN o.state IN ('UNSEEN', 'SEEN') THEN 1 ELSE 0 END) AS live_count,
          SUM(CASE WHEN o.state = 'DELETED' THEN 1 ELSE 0 END) AS deleted_count
   FROM item_occurrences o
   LEFT JOIN extracted_items i
     ON o.language_tag = i.language_tag AND o.item_type = i.item_type AND o.expression = i.expression
   WHERE o.media_id = ?
   GROUP BY o.sentence
   ```
3. Fetch saved clip sentence set for `mediaId`:
   ```sql
   SELECT sentence FROM saved_video_clips WHERE media_id = ?
   ```
4. Merge in Kotlin by `cue.text` in `O(N)`. For a 400–800 cue anime episode, this executes in a few milliseconds on `AppIo.io`.

### 3.4 Layout & UI design

- **Top bar:**
  - Back button (`ic_arrow_back`), two-line header:
    - Title: `S1E4 · <episodeTitle>` (or `showName` + `S#E#`)
    - Subtitle: `showName · N行` (plus filtered count when searching/filtering, e.g., `12 / 418行`)
- **Search bar (in-memory filter):**
  - Compact `EditText` (`文を検索…`) filtering `allLines` in memory by substring match on `line.text` (instant, zero SQL per keystroke).
- **Compact filter chips (`ChipGroup`, single-selection, optional — D2):**
  - `すべて` (default — full chronological transcript)
  - `未読あり` (`unseenWordCount > 0` — jump straight to lines with active unseen vocabulary)
  - `保存済み` (`hasSavedClip` — lines with permanently saved video clips)
  - Soft-deleted lines (`deletedWordCount > 0 && liveWordCount == 0`): stay visible in `すべて` with reduced alpha (0.45f) + subtle strikethrough/muted styling so chronological flow isn't broken, and are excluded from `未読あり`.
- **Chronological `RecyclerView` (`item_episode_transcript_row.xml`):**
  - Left column: monospace/tabular timestamp (`MM:SS`, or `H:MM:SS` if `>= 1h`), muted secondary color (`12sp`).
  - Main column: `line.text` (`15sp`, `TextLocales.apply(..., languageTag)`, multi-line wrap, never ellipsized).
  - Right/inline subtle metadata (only when non-empty):
    - Unseen badge (e.g., `未読 2`, tinted `colorPrimary`) when `unseenWordCount > 0`.
    - Clip badge (`▶`) when `hasSavedClip == true`.
- **Row tap behavior:**
  - Opens `SentenceDetailActivity.newIntent(context, photoId = -1L, sentence = line.text, languageTag = languageTag, mediaId = mediaId, cueId = line.cueId)`.
  - On return (`onResume`), reloads occurrence summaries & saved-clip flags (preserving scroll position!) and calls `UndoUi.maybeShow(binding.root, miningRepository) { reload() }` so sentence deletion or word edits performed inside `SentenceDetailActivity` immediately reflect and offer Undo.

### 3.5 Small `SentenceDetailActivity` enhancement for Phase 1

Add optional `EXTRA_CUE_ID: Long = -1L` to `SentenceDetailActivity.newIntent(...)` (default `-1L`, 100% backward-compatible with every existing caller):
- Extend `MiningRepository.findVideoCueContext(mediaId, sentence, cueId = -1L)` (`StremioWrites.kt:440`) so when `cueId > 0L`, it selects `WHERE id = ? AND doc_id = ?` instead of `WHERE doc_id = ? AND text = ? ORDER BY start_ms LIMIT 1`.
- Result: tapping the second occurrence of `"何？"` at `18:40` slices the frame & audio from `18:40`, not `02:14`!

---

## 4. Phase 2 — Separate View for Next & Previous Lines

The user specifically requested: *"phase two would have separate view to view next and previous lines."*

### 4.1 Why a separate view (and how it fits the navigation graph)

`SentenceDetailActivity` is already dense (media preview, play/save/adjust controls, word chips / word editor, provenance, sentence text, amend/delete). Keeping surrounding-line browsing in a **dedicated view** (`EpisodeContextActivity` or a dedicated mode of `StremioEpisodeTranscriptActivity` opened from `SentenceDetailActivity`) keeps `SentenceDetailActivity` uncluttered while giving generous room to read multi-line dialogue exchanges.

### 4.2 Entry point from `SentenceDetailActivity`

When a sentence is backed by `video_cues` (`mediaId >= 0L && videoCueCtx != null`):
- Add a compact button in `SentenceDetailActivity` near the provenance header or below the sentence text: **`前後の文`** (Context / Prev & Next lines).
- Tapping it launches the Phase 2 view with `(mediaId, docId, cueId, sentence, languageTag)`.

### 4.3 Two clean shapes for the Phase 2 view (Decision **D4**)

- **Option D4a — Focused Context Window Screen (`SentenceContextActivity`, recommended if you want a distraction-free prev/next reader):**
  - Opens centered on the **anchor sentence** (visually highlighted with `colorSecondaryContainer` + accent left bar).
  - Shows the preceding lines above (default window: e.g. 5 lines before) and following lines below (default window: 5 lines after), in chronological order with timestamps (`MM:SS`).
  - `▲ 前の行を読み込む` / `▼ 次の行を読み込む` buttons at the top/bottom expand the window in +5 or +10 line increments (all the way to start/end of episode if desired), plus a header action **`エピソード全体`** to jump straight into the full Phase 1 `StremioEpisodeTranscriptActivity` scrolled to the anchor cue.
  - Tapping any neighbor line opens that neighbor's `SentenceDetailActivity` (with its exact `cueId`!), letting you inspect its words, create a card, or slice its screenshot/audio.
  - **Duplicate-line disambiguation:** If `SentenceDetailActivity` was entered from `WordGrammarDetailActivity` (no `cueId` known) and the sentence appears multiple times in `stremio_cues`, show a small selector chip (`1 / 2 · 02:14 ▾`) in the header to switch between timestamps in the episode!
- **Option D4b — Reuse `StremioEpisodeTranscriptActivity` with anchor mode:**
  - Tapping `前後の文` opens `StremioEpisodeTranscriptActivity` pre-scrolled to `anchorCueId` with that row highlighted and a quick "anchor" jump button.
  - Simpler code footprint (one screen instead of two), though less focused than a tight prev/next context reader.

*(Note: D4a and D4b share the exact same `stremio_cues` query and `EpisodeTranscriptLine` model — D4a can even link into Phase 1's full list.)*

### 4.4 Optional Phase 2+ enhancements (explicitly parked unless wanted)

- **Audio/frame preview for a neighbor line or merged multi-line slice:** Since `stremio_cues` already has `start_ms`/`end_ms` for every line, Phase 2 could later allow playing audio of a neighbor line or expanding an Anki card's context sentence to `prev + current + next`. Not required for Phase 2 MVP; zero schema changes needed to add later.
- **Photo-backed sentence neighbors:** For `media_refs.kind = 'photo'`, `scraped_photos.extracted_text` holds all sentences of the screenshot in order, so a future extension could offer `前後の文` for multi-sentence photos too using the same UI shell.

---

## 5. Schema, migration, and backup impact

- **Schema version:** Stays at **v17** (zero `ALTER TABLE`, zero new tables).
- **`backup_bundle.py` / `RecoveryManager`:** Zero changes required (`stremio_cues`, `stremio_cue_documents`, `stremio_ledger`, `media_refs`, `item_occurrences`, `saved_video_clips` are already part of `mining.db`).
- **Existing mined episodes:** Work immediately on install with no re-mining.

---

## 6. Edge cases & invariants

| Edge case | Handling |
| --- | --- |
| Episode has 0 cues or `doc_id` missing | Guard before opening; if opened with stale `docId`, resolve active `doc_id` for `videoId` via `media_refs(active=1)` or show empty state (`データがありません`). |
| Episode re-mined to a new generation | Always resolve `media_refs` with `kind = 'video_cues' AND active = 1`; retired generations are never queried. |
| Duplicate identical sentence at 2 timestamps | Both cues render in chronological order. Passing `cueId` into `SentenceDetailActivity` anchors video slicing & Phase 2 context to the exact timestamp tapped. |
| Overlapping / same-`start_ms` ASS cues | Deterministic SQL sort: `ORDER BY start_ms ASC, end_ms ASC, id ASC`. |
| Zero-candidate cues (e.g. `はい`, `えっ`) | Included in chronological view with `liveWordCount = 0`. Tapping still opens `SentenceDetailActivity` cleanly (word chips show only `編集` so the user can even manually add a word, and video slicing works because `videoCueCtx` resolves via `stremio_cues`!). |
| Soft-deleted sentence (`文を削除`) | Cue stays in `stremio_cues` (preserves chronological context & undo). Detected via `deletedWordCount > 0 && liveWordCount == 0` and styled muted/strikethrough. |
| Post-mine `offset_ms` adjustment | `stremio_cues` preserves relative chronological order monotonically; timestamps display `start_ms` formatted as `MM:SS` (same timing coordinate system used in `VideoSliceService` before delta nudge). |
| Activity rotation / teardown | Read queries run on `AppIo.io` with `if (isFinishing || isDestroyed) return@runOnUiThread`; `onDestroy` closes activity's `miningRepository` safely (matches `ExtractedListActivity`). |
| Long episodes (800+ cues) | `RecyclerView` + `LinearLayoutManager` handles 1,000+ rows effortlessly; occurrence stats loaded in 1 grouped SQL query, never N+1. |

---

## 7. Open decisions for user ruling

Before implementing, please rule on these 5 points (defaults recommended):

1. **D1 — Episode row tap in `StremioEpisodesActivity`:**
   - **D1a (Recommended):** Checkbox toggles selection; tapping the row body of a **mined** episode opens the chronological transcript view (with a `›` chevron indicator); unmined rows still toggle checkbox on row tap.
   - **D1b:** Whole-row tap keeps toggling checkbox; add an explicit `開く` / `›` button on mined rows.
2. **D2 — Filter chips on Phase 1 Episode Transcript View:**
   - **D2a (Recommended):** Include search box + 3 lightweight filter chips (`すべて` / `未読あり` / `保存済み`).
   - **D2b:** Bare chronological list + search box only (no filter chips).
3. **D3 — Unseen word count badge on each transcript line:**
   - **D3a (Recommended):** Show subtle `未読 N` pill on lines with unseen active words + `▶` icon on lines with saved video clips, and mute soft-deleted lines.
   - **D3b:** Timestamp + sentence text only (minimalist).
4. **D4 — Phase 2 surrounding-lines view shape:**
   - **D4a (Recommended):** Dedicated focused `SentenceContextActivity` showing ±5 lines around the anchor sentence with `前の行 / 次の行` expand buttons + a button to jump into the full Episode Transcript.
   - **D4b:** Open `StremioEpisodeTranscriptActivity` directly, pre-scrolled and highlighted at the anchor line.
5. **D5 — Rollout order:**
   - **D5a (Recommended):** Implement Phase 1 first (verify on device), then Phase 2.
   - **D5b:** Implement Phase 1 and Phase 2 together in one pass.

---

## 8. Test plan (when implementing)

- **Pure-JVM unit tests:**
  - Timestamp formatter (`MM:SS` and `H:MM:SS`, clamping negative values).
  - Transcript filter/search predicate (`ALL` / `HAS_UNSEEN` / `SAVED_CLIP` + substring search, soft-deleted classification).
  - Phase 2 context window slicing (boundary clamping at start/end of episode, expanding earlier/later, duplicate-sentence index resolution).
- **Instrumented SQLite tests:**
  - `loadEpisodeTranscriptLines(docId, mediaId)`: chronological ordering with same-`start_ms` tie-break, accurate `unseenWordCount` / `liveWordCount` / `deletedWordCount`, `hasSavedClip` join, zero-candidate cues preserved, retired `media_refs` excluded.
  - `findVideoCueContext(mediaId, sentence, cueId)`: disambiguates duplicate identical sentences in the same episode by `cueId` and preserves fallback when `cueId = -1L`.
