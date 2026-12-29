# Library update UI jank: updates widget refresh storm

## Problem

The library screen janks badly while a library update runs (also reported upstream in
Mihon, not present in Tachiyomi). Measured on a Pixel 9 Pro Fold (dev app, 351-title
library):

- Scrolling the library normally: 1.5% janky frames, 90th percentile 10 ms.
- Scrolling during a library update that changes data: 18–34% janky frames, 90th/95th
  percentile 150–200 ms, 99th 250–450 ms, dozens of slow-UI-thread frames.

The app's own library pipeline was ruled out by instrumentation: during the update the
`libraryView` query/mapping/filter/sort runs off the main thread in ≤7 ms per emission,
and the state flow dedupes to a handful of recompositions. The actual cause is the
home-screen **Updates widget** (Glance):

- Its session (`SessionWorker`) lives ~45 s. `BaseUpdatesGridGlanceWidget.provideGlance`
  live-collects `getUpdates.subscribe(false, DateLimit)` with `collectAsState`, and
  `prepareData()` reloads every visible cover on each emission with
  `memoryCachePolicy(CachePolicy.DISABLED)`.
- During a library update every manga/chapter write re-emits the updates query, so the
  widget session re-renders and reloads all covers hundreds of times inside the app
  process: 3,718 cover loads (10 covers × 364) in 50 s in one run, 2,851 cover loads in
  22 s in a fresh-launch reproduction. The main thread is ~55% busy and the library's
  frames stall behind the widget work.
- `WidgetManager` additionally calls `updateAll()` for every distinct updates-list change,
  feeding the session throughout the update.

Tachiyomi had no such widget, which is why the problem appeared with Mihon.

## Fix

1. **Widget loads one fresh snapshot per settled change** instead of reacting to every DB
   write: `BaseUpdatesGridGlanceWidget` debounces the updates flow (2 s) and skips
   unchanged lists before `prepareData()`, so a burst of library-update writes produces at
   most one cover reload once writes settle.
2. **Debounce widget update triggers in `WidgetManager`**: trailing 2 s debounce before the
   distinct check and `updateAll()` calls, so the manager refreshes the widget once after
   the update instead of repeatedly during it.
3. **Enable the memory cache for widget covers**: drop
   `memoryCachePolicy(CachePolicy.DISABLED)` in `prepareData()` so refreshes reuse decoded
   covers (≤ rows×cols small 58×87 dp bitmaps).

## Verification

- Pre-fix fresh launch (widget session alive, library update + scrolling, 22 s):
  28–34% janky frames, 90th percentile 150–200 ms, 99th 250–450 ms, 41 slow-UI frames;
  logcat showed 2,851 widget cover loads (17 covers, ~282 each) and failed SAF lookups.
- Post-fix same procedure: 2.0–4.9% janky frames settling down to ~2%, 90th percentile
  12–13 ms, 95th 14–23 ms, 99th 25–57 ms; 100 cover loads total for the whole run
  (32 covers, ≤8 each); 0 failed SAF lookups. Idle scrolling baseline on this device is
  1.5% janky / 90th 10 ms.
- Both workers finished `SUCCESS` and logcat had no widget update errors. The refresh
  path stays live through the debounced flow / `WidgetManager`; widget pixels were not
  visually inspected while the device screen was off.
