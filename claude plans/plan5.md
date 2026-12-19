# Plan 5: read Instagram Reels, posts and carousels (download → extract → delete)

Owner's call (2026-12-06): personal use, so download the Reel video, pull out what
it says and shows, then delete the file. Automatic, inside the app, fast.

## Ground rules

- Download on the phone, logged out, public Reels only. Never with notly.save's
  login (keeps the Meta app and DM collector safe). Instagram's terms forbid this;
  it is a personal-use setting, off by default, labelled as such.
- The video file is deleted as soon as extraction ends, success or failure.
- Audio leaves the phone only to our own Worker (Whisper on Workers AI); the
  privacy page gains a line saying so.

## Step 0: spike (decides everything after it)

On the laptop, with 3 Reel links from the owner:
- Can a logged-out request get a direct video URL? Try the Reel page and its
  `/embed/` page, as a phone browser would. Record what works and its size/time.
- Run Workers AI Whisper (`@cf/openai/whisper-large-v3-turbo`) on the audio of a
  Hindi/Hinglish Reel: quality and time.
If no logged-out route works, stop and report; don't add login-based scraping.

### Step 0 results (2026-12-06)

- Logged-out page loads with a **mobile** UA (`/reel/<id>/`, `/embed/…`): ~600 KB JS
  shell, no media data. My own probes of Instagram's private API were stopped by
  Claude Code's permission check; the owner ran yt-dlp instead.
- `yt-dlp 2026.11.23` (owner's `pipx run`, no curl_cffi) got the video **and an
  audio-only stream** for all 3 Reels, logged out. Without impersonation it skips the
  GraphQL call and uses its fallback: GET `https://www.instagram.com/p/<shortcode>`
  with a **desktop Chrome UA**, then reads `<script data-sjs>` JSON →
  `RelayPrefetchedStreamCache` → `xig_polaris_media.if_not_gated_logged_out`, which
  holds `caption.text`, `user.username`, `video_duration`, `video_versions[].url`,
  `video_dash_manifest` (audio-only `BaseURL`) and `comments_connection` (top comments).
  A redirect to `/accounts/login` = anonymous rate limit.
- Audio-only stream: HE-AAC .mp4, 85–252 KB for 14–31 s, downloads in 0.16–0.24 s.
- Whisper (`/transcribe`, deployed): reads the HE-AAC file as is; 1.4–3.9 s warm,
  9–18 s on a cold start. Speech Reel (English + Hindi lyrics, Roman script): good.
  Music-only Reels: invented text. Filter in the Worker (avg log-prob ≥ −0.7,
  compression ≤ 2.0, ≥ 3 words) blanks both music Reels, keeps the speech one;
  voice-activity filter made it worse ("Thank you."), so it's off.

**Chosen route:** the app does yt-dlp's fallback itself (one page load per Reel,
desktop UA, logged out). Expect it to break when Instagram changes the page; the item
then simply keeps its caption, and yt-dlp's changelog shows what to change.

## Step 1: phone pipeline (only if step 0 passes)

New `ReelMediaWorker` in the existing WorkManager chain, after a Reel is saved
(share sheet or DM inbox), on Wi-Fi or mobile data per a setting:
1. GET `/p/<shortcode>` (desktop UA), parse the media JSON; take the DASH audio-only
   `BaseURL` (fallback: smallest `video_versions` entry) and download to cache (cap 4 MB).
2. POST the audio file as is to `/transcribe` (done: per-install cap 100/day, 300/day overall).
3. On-screen text: `MediaMetadataRetriever` on the smallest video version grabs ~6
   frames → ML Kit OCR (already in the app, stays on the phone).
3b. Top comments (up to 10) from `comments_connection`: stored as extracted content
   "comments", used for search and sorting like the caption.
4. Store as extracted content "transcript" and "ocr" (existing table), re-index for
   search, re-run sorting (transcript counts as body text, so the 12-word evidence
   bar is usually met).
5. Delete the file in `finally`.

### Posts and carousels (owner, 2026-12-06)

The same `/p/<shortcode>` media JSON covers single-image posts and carousels
(`carousel_media[]`, each with `image_versions2` or `video_versions`). Per slide:
images → ML Kit OCR on the phone (no AI service); video slides → audio → `/transcribe`.
Caption and top comments as above. Slide texts are stored in slide order. Cap: 10 slides.
No new AI service anywhere: OCR is on-device, transcription and sorting use the
Workers AI / Groq already in place. Skipped: describing photos with no text in them
(would need a vision model); add if text-free photo posts turn out to matter.

## Step 2: settings and copy

Settings › "Read Reels' audio and on-screen text" (off by default). Privacy page line.
Item detail shows "Transcript" only when one exists (acceptance #10).

## Verify

- [x] Step 0 results written here (route, timings, Hindi quality)
- [x] Worker tests for `/transcribe` (auth, cap, size limit, the 3 measured Reels): 31/31; live check matches
- [ ] Unit test: extracted transcript feeds the classifier and search
- [ ] On the phone: share a carousel → each slide's text appears, in order
- [ ] On the phone: share a Reel → transcript + OCR text appear within ~30 s,
      cache folder empty afterwards
