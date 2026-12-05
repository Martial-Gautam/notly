# Plan 2: privacy and data-deletion pages, then publish the Meta app

## Why

Real Instagram DMs reach notly.save (conversation visible via the API, `messages`
subscribed), but Meta sends no webhooks: "Your app must be published, regardless of
app review status, to receive webhooks." Unreviewed + published = webhooks only for
accounts with a role (our two testers), which is what we want for now. Publishing
needs a privacy-policy URL and a data-deletion URL.

## Changes

1. Two static pages on GitHub Pages (repo made public 2026-12-06), served from `docs/` on main:
   - `docs/privacy.html`: what Notly stores on the phone, what goes to the Worker / Groq /
     Workers AI / YouTube / Meta, that screenshot text never leaves the phone, 30-day
     inbox cleanup, contact email.
   - `docs/delete.html`: how to delete: uninstall clears the phone; for server data, email
     with the Instagram/Telegram account. Contact email: ranveer.aangan@gmail.com. (The app has no unlink button yet.)
2. Commit, push, enable Pages (main, /docs).
3. Meta dashboard (owner, guided): App settings › Basic → Privacy policy URL,
   User data deletion (instructions URL), app icon from `branding/notly/final/app-icon/`,
   category; then Publish.
4. Live test: code DM links; a Reel arrives with its caption.

## Verify

- [x] Both pages 200 at https://martial-gautam.github.io/notly/ (commits 7b9fe8a, 77c7676)
- [x] Meta accepts the URLs and the app shows Published
- [x] Code DM → linked (2026-12-06 03:35)
- [x] Reel reached the Worker with caption (03:38); phone pulled + acked it on app start (03:43)
