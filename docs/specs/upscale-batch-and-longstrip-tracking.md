# Batch upscaling of downloads + long-strip read tracking

Status: accepted (2026-12-28)

## Goal

Upscale downloaded chapters in a background job so the reader shows sharp pages
immediately (no in-reader enhancement wait), and make long-strip reading mark a
chapter read when its last page is finished.

Device target: Google Pixel Fold (Tensor; Vulkan GPU path, no QNN/MediaTek NPU).

## Decision log

- Foundation: fork of `HaoweiLi97/mihon_img_upscale` at `master` (v1.3.24).
- **Upscaled pages replace the downloaded chapter in place**: the downloaded
  chapter (directory of images or `.cbz` archive) is rewritten with upscaled
  pages; the original is backed up and restorable. The reader then needs no
  changes to display sharper pages. Legacy directory chapters are the user's
  current download layout (chapter archive format = none), so both layouts
  are supported.
- **Trigger**: manual "Upscale" action for downloaded chapters — per-chapter
  action, multi-select on the manga screen, and "upscale all downloaded".
  Runs as a foreground WorkManager job with notification progress and cancel.
  Auto-upscale-after-download is a possible later toggle, not in v1.
- **In-reader enhancement stays** (user setting, default on for online pages),
  but is skipped for chapters that were batch-upscaled.
- **Upscale configuration** is chosen per job from a prompt of built-in methods;
  the recommended method (top row, labelled Recommended) is picked from the
  manga's categories: `webtoon` → Real-ESRGAN Anime 2x (colored webtoons),
  `manga` → Real-CUGAN Pro 2x Conservative (B&W manga), anything else falls
  back to the manga method. Backend and size limits still come from the
  reader enhancement settings.
- Chapters with an original backup show an **Enhanced** label in the chapter
  list; a Restore button in the selection menu puts the original back.
- **Long-strip tracking bug**: fork commit `f6c89e842` replaced upstream's
  `findLastEndVisibleItemPosition()` with a "most visible child" heuristic
  (`WebtoonViewer.findActiveItemPosition()`). A full-height next-chapter
  transition can out-rank a short last page, so `onPageSelected(lastPage)`
  never runs, `ReaderViewModel.updateChapterProgress()` never sees
  `pageIndex == pages.lastIndex`, and the chapter stays unread (and the tracker
  update never fires). Fix: when scrolling forward past a chapter's last page
  into its transition or the next chapter, report that last page as selected
  first; keep the most-visible rule for enhancement priority.

## In scope

- "Upscale" action for downloaded chapters (per chapter, multi-select, all
  downloaded in a manga).
- Background worker: decode pages of the downloaded chapter, upscale with the
  existing engine, encode, rewrite the chapter in place; keep the original in
  `<storage>/upscale-originals/<source>/<manga>/<chapter>`; restore action for
  a chapter.
- Mark upscaled chapters so the reader's in-reader enhancement skips them.
- Progress notification + cancel; a cancelled/crashed job leaves the original
  chapter untouched.
- Long-strip fix: finishing a chapter (with or without a next chapter) always
  marks it read and triggers the tracker update.

## Out of scope

- `.cstr` archives, cloud-synced/remote-streamed chapters.
- Auto-upscale on download (may be added later).
- Per-chapter model/scale overrides.

## Definition of done

- On device: download a chapter, press Upscale, job completes; pages in the
  rewritten CBZ are ~2x the original dimensions; opening the reader shows the
  upscaled pages with no enhancement queue; the original exists in the backup
  folder and restores.
- Cancel or kill mid-job leaves the downloaded chapter readable/unchanged.
- Long-strip: swiping from the last page into the next chapter's transition
  marks the chapter read in the chapter list and fires the tracker update; the
  final chapter (no next chapter) marks read when the last page is reached.
- Unit test for the selection/completion rule (fails before fix, passes after);
  debug + release builds compile.
