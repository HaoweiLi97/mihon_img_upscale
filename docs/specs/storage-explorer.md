# Storage explorer: downloads and upscale originals

## Problem

The library's "downloaded" badge counts raw chapter folders (`DownloadCache.getDownloadCount`
= `chapterDirs.size`), while chapter rows and auto-delete-after-read match downloads to chapters
by generated folder name (scanlator + chapter name + URL hash). When chapter metadata changes
(e.g. Warrior Grandpa: folders named `www.mangakakalot.gg_Chapter 115_…` but DB chapters now
scanlator `www.mangagoku.com`), leftovers become invisible to the app: they are counted in the
badge, never shown as downloaded, never cleaned up by read-triggered deletion. `*_tmp` download
folders and title folders not in the library leak the same way. Users currently have to use a
file manager on the storage root to find and delete them.

## Goal

A disk-first explorer that scans the storage root itself, so every file is accounted for and can
be deleted at will, independent of DB/name matching.

## Scope (v1)

- **Entry point**: new "Storage explorer" preference row in `More → Data and storage`
  (`SettingsDataScreen`), opening a new screen.
- **Sections**:
  1. **Downloads** — `downloads/<source>/<title>/<entry>` where entries are chapter dirs,
     `.cbz`/`.cstr` files, or `*_tmp` dirs.
     - Title row: folder title, source name, chapter count, size on disk; tags when applicable:
       **Not in library** (folder doesn't map to a library manga by source + generated dir name),
       **Temp** / **Leftovers** hints.
     - Chapter row (on expand): entry name, size, tags **Temp** (`_tmp`) and **Leftover**
       (entry doesn't resolve to any chapter of the mapped manga, e.g. old scanlator/URL hash).
     - Bulk action **Delete all temp folders** (with count, behind confirm).
  2. **Upscale originals** — `upscale-originals/<source>/<title>/<chapter>` backups, same
     title → chapter structure, sizes, title-level and entry-level delete.
     Deleting a backup keeps the upscaled chapter files and marker; the chapter loses its
     **Enhanced** tag and restore ability (tag is derived from backup presence).
- **Header**: total size of both sections, title/chapter counts.
- **Loading screen**: the whole Downloads + Upscale originals scan (listing plus every title's
  size) runs behind a full-screen loading indicator; the list appears only once totals are known.
- **Storage usage pie**: donut chart at the top of Downloads showing the top 6 titles plus an
  "Other (N titles)" slice, with a colour-keyed legend of sizes; the centre shows the downloads
  total. Each Downloads row also shows its share of the downloads total (e.g. `12.2%`).
- **Cover art**: title rows show the library cover (via the existing `MangaCover` model) when the
  folder maps to a library title, otherwise a folder placeholder.
- **Sizing**: computed with one SAF child-documents query per directory (cursor carries each
  child's size) instead of a `length()` query per file; falls back to per-file sizing when the
  URI is not a document tree. Results are sorted once before display.
- **Sorting**: titles by size descending, then name; chapters in on-disk order.
- **Delete**: title-level and entry-level in both sections, each behind a confirm dialog.
  Deletion works on the `UniFile` path directly (any entry, DB-independent), then refreshes
  `DownloadCache` so library badges and chapter downloaded indicators update immediately.
  DB chapter rows, read state and upscaled markers are never modified.
- **Out of scope**: `local/` and `autobackup/` roots, reading/renaming files, removing DB rows,
  recovering orphaned files.

## Design

- **Scanner** (`data/storage/StorageExplorer` + pure helpers): walks
  `StorageManager.getDownloadsDirectory()` and `getUpscaleOriginalsDirectory()` with `UniFile`.
  Pure classification helpers (temp suffix check, library-title mapping by source id + sane
  folder name, chapter resolution using `DownloadProvider.getValidChapterDirNames` /
  `getMangaDirName`) unit-tested on JVM.
- **Deletion**: `UniFile.delete()` on the target entry; afterwards invalidate/refresh
  `DownloadCache` + emit changes. No WorkManager job — deletes are quick; refresh UI list from
  disk on completion.
- **UI**: Voyager screen + screen model (`ui/storage/StorageExplorerScreen`), Compose
  presentation in `presentation/storage/`; expandable title rows, confirm dialogs, loading
  indicator while sizes stream in.
- **Strings**: additions in `i18n/.../base/strings.xml`.

## Verification

- JVM unit tests for classification helpers (temp, library title mapping, chapter resolution).
- On device (`/sdcard/migo`): explorer totals match `du` (downloads 2.8 GB, 57 titles, 30 tmp
  dirs); sizes eventually show for every title; Warrior Grandpa shows 7 chapters + 2 tmp with
  leftover/temp tags; delete a tmp folder → disappears, badge refresh; delete a title → row
  gone and library badge for it drops to 0; originals section lists enabled chapter backups and
  deleting one removes the Enhanced tag on that chapter while leaving the pages intact.
