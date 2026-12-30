# Download readiness, transfer queue button, Updates upscale, batch upscale quality

Status: implemented (2026-12-29)

## Goals

1. Start downloading newly found chapters as soon as each manga is updated during a library
   update, instead of waiting for the whole scan to finish, so new chapters can be read while
   the update is still running.
2. Show the download queue's Pause/Resume button directly on the transfer queue screen again
   (it was only in the per-section overflow menu in this fork; upstream shows it on the screen).
3. Expose batch upscaling from Recent updates: an Upscale action for downloaded chapters and
   the Enhanced label for chapters that have an original backup.
4. Make batch-upscaled chapters look right for all methods.

## Changes

### 1. Auto-download new chapters during the library update

`LibraryUpdateWorker` queued new chapters with `autoStart = false` and only called
`downloadManager.startDownloads()` after every manga had been updated. It now calls
`downloadManager.downloadChapters(manga, chapters)` (autoStart = true) per manga, so the
download worker starts on the first found chapter; later chapters join the running queue while
the update continues. The post-update `startDownloads()` call stays as a safety net.

### 2. Transfer queue Pause/Resume button

`DownloadQueueScreen` shows a Pause/Resume `TextButton` (Pause/PlayArrow icon plus label) in
the top app bar while the download queue is non-empty. It collects the existing
`DownloadManager.isDownloaderRunning` WorkManager flow through the view model, and calls
`pauseDownloads()` / `startDownloads()`. The button sits in the app bar rather than as a
FloatingActionButton because this fork's queue list is a legacy `AndroidView` (RecyclerView)
that draws over and hides the Compose FAB layer. The section overflow menu is unchanged (it
also covers uploads).

Verified on device: with a download active the app bar shows `Pause`; tapping it changes the
button to `Resume` and the notification to "Paused - Downloads paused"; tapping `Resume`
returns to "1 active" and `Pause`.

### 3. Recent updates: Upscale action and Enhanced label

- `UpdatesItem` now carries `isUpscaled`. `UpdatesViewModel` computes the enhanced chapter ids
  for downloaded update rows from `UpscaleManager.enhancedChapterIdsForUpdates` (backup folder
  presence), refreshed when the updates list or `UpscaleManager.changes` changes.
- `UpdatesUiItem` shows the `Enhanced` label (`upscale_chapter_label`) next to the chapter name
  for enhanced rows; there is no inline Upscale button on the row.
- While a chapter is being enhanced, `UpscaleManager.activeProgress` publishes the active
  chapter and page count; the manga chapter list and Updates rows show `Enhancing N%`
  (`upscale_progress_label`) in place of the Enhanced tag, and it clears when the chapter ends.
- Long-pressing rows into selection mode shows the Upscale action in the bottom action menu
  (alongside Restore for enhanced chapters), matching the manga screen. Choosing Upscale opens
  the existing `UpscaleChaptersDialog` with the category-based recommended method first;
  selecting a method enqueues `UpscaleWorker` per manga.

### 4. Batch upscale quality on long pages

`BatchImageUpscaler` used the reader's "Max processing resolution" setting (default
1600x1600) to prescale every source page before running the model. Any long webtoon strip
taller than 2x1600 produced an output smaller than the source (measured on a 720x13105 page:
176x3200 output), looking much worse than the original on every method. Batch upscaling now
prescales only when the *output* bitmap would exceed 16 megapixels (about 64 MB ARGB) or the
16383px side limit of Android's WebP encoder, using `batchPrescaleSize()`, so normal and long
pages are processed at source resolution (or as close as those output limits allow) and the
result is larger than the source in both dimensions. The 16 MP cap also keeps a page inside the
reader's 64 MB strip budget: larger pages were freed when scrolled off screen and re-decoded
on the way back (seconds of loading), which made enhanced webtoons feel broken. Out-of-memory
during inference skips the page instead of failing the chapter.

### 5. OpenMP crash during model load

`libwaifu2x-jni.so`'s bundled LLVM OpenMP runtime aborted in
`__kmp_create_affinity_none_places` (SIGABRT on the DefaultDispatch thread) during
`ncnn::Net::load_model` when a CPU was hotplugged offline: `KMP_AFFINITY=disabled` makes libomp
build its topology from `__kmp_xproc` while `__kmp_avail_proc` counts only online cores.
`configure_android_openmp()` now sets `KMP_AFFINITY=none` (still affinity-capable, no binding)
with `KMP_TOPOLOGY_METHOD=flat`, so topology and masks use the same process mask.

### 6. Cleanup of upscale originals

`DownloadManager.deleteChapters()`/`deleteManga()` only removed download folders, leaving the
matching backup under `upscale-originals/` behind forever (and empty manga/source folders).
Deleting an enhanced chapter now also deletes its backup directory/file and prunes empty
backup folders; deleting a manga removes its whole backup folder. Cancelled or failed
enhancements also drop the backup after a successful rollback (CBZ backups are only created
right before the archive is replaced), so a chapter that is not actually enhanced never keeps
a stale backup that would show as `Enhanced`.

## Verification

- Unit tests: `UpscaleArtifactsTest` (batch prescale cases), `UpscaleMethodTest`,
  `StorageExplorerRulesTest`.
- On device (Pixel 9 Pro Fold): Dr. Choi Tae-Soo ch. 327 (17 pages incl. 720x13105 strips)
  upscaled with Real-ESRGAN Anime; tall pages encode at up to 16382px tall instead of
  176x3200, the `Enhanced` label appears next to the chapter, and the Updates tab shows the
  Enhanced label and offers Upscale in the long-press selection menu. Progress: Reborn Rich
  ch. 244 showed `Enhancing 0%` -> `1%` -> `2%` -> `4%` -> `5%` -> `7%` in both the Updates row
  and the manga chapter list during a Real-ESRGAN run.
- Deletion: enhanced The Regressed Mercenary's Machinations ch. 109 (22 pages), deleted it via
  the chapter selection menu; its download folder, `upscale-originals/.../Chapter
  109_2d057b`, and the now-empty backup manga folder were all gone afterwards.
