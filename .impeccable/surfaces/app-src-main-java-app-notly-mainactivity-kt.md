---
version: 1
slug: "app-src-main-java-app-notly-mainactivity-kt"
primary_target: "app/src/main/java/app/notly/MainActivity.kt"
related_targets: ["app/src/main/java/app/notly/CategoryUi.kt","app/src/main/java/app/notly/ShareReceiverActivity.kt"]
---

# Notly app shell (Library, Search, Chat, Detail, Settings, Share card)

Mode: Operate. Platform: Android (Compose, Material 3).
Audience/job: young Indian users find a saved Reel, video, page or screenshot again in seconds; save in seconds from other apps.
Constraints: Material navigation and controls; system Back; edge-to-edge insets; 48dp targets; font scale to 200%; dark theme first-class.

## Direction contract

THESIS: Your saves are a wall of vertical posters, each painted in its category's colour. Refuses the category default of grey list rows with square thumbnails.

OWN-WORLD: Hand-painted cinema hoarding. Ink #14101C, poster paper #F6F1EA, magenta #C2185B (brand, selection), turmeric #F2A007, peacock #00897B, plus one flat paint per top-level category. Yatra One for display only (brand, screen and section headers); Roboto for all UI and body. Flat colour fields, no gradients, glass or grain. Raises: suggested category = dashed plate, filed = solid plate (from Emission Line Rail); arrivals from Instagram/Telegram/computer keep a New tab until opened (Gate Board); poster-size headers with chrome removed (Metro); fixed furniture on every poster: platform badge, category plate, date (Character Catalog); flat unmodulated colour only (Zoo Map).

STORY: Open the app, see the latest saves as posters, spot one by its thumbnail and colour, or search or ask the chat; sort the unsure few in one pass.

FIRST VIEWPORT: Brand in Yatra One top-left, settings top-right; pill search field below (52dp, 2dp ink outline); colour-filled category chips; poster-size "Recently saved" header with a one-line status (new arrivals, items to sort); two-column wall of 9:16 posters, thumbnail on top, painted title band below; ink bottom navigation bar: Library, Search, Chat, magenta active pill.

FORM: Hoarding Wall, candidate 5 of 7 on the ordered list. seed:e7554d9188102e3e

FINISH: unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance
