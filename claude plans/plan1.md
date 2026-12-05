# Plan 1: what's left (as of 2026-12-06)

Earlier work (Phases 1–3, Hoarding Wall redesign, library chat, Instagram DM
collector) shipped without plan files; git log is its record. From here on,
each change gets its own plan.

## Built (in code)

- [x] Share-sheet save, enrichment, library, search (b113a23)
- [x] Categories + auto-sorting with corrections (8918f26, 838a4b2)
- [x] Save copied tile, OCR for screenshots (643a5ab)
- [x] Cloudflare Worker: AI sorting, YouTube details, Telegram collector (8481b96, 19468a7, bae981b)
- [x] Hoarding Wall redesign (fbee179)
- [x] Library chat + Instagram DM collector (d8c7efb)

## Live

- [x] Worker deployed at `https://notly.ranveer-aangan.workers.dev` (Notly's own Cloudflare account, separate from Aangan); `/health` → groq ✓ youtube ✓ telegram ✗
- [x] App built with that URL (`gradle.properties` → `notly.workerUrl`)
- [x] Live Worker already has chat + Instagram routes (`/chat` 401 without token, `/ig` answers)
- [x] Migration 0002 (Instagram) is on the live D1 (checked 2026-12-06)
- [x] `IG_VERIFY_TOKEN` set; `/ig` webhook verification answers 200
- [x] Meta app "Notly" (Unified login, business portfolio Notly); notly.save + martial_gautam as Instagram Testers; webhook verified, `messages` subscribed
- [x] `IG_APP_SECRET` (App settings › Basic secret), `IG_USERNAME = notly.save`, deployed e28a032d
- [x] Dashboard "Test" event reaches `/ig`, signature OK (03:13)
- [x] Parser also reads `entry[].changes[{field:"messages"}]` (the Test's shape); test added, 30/30 pass, deployed ac372422
- [x] Checked with a notly.save token: `messages` subscribed, conversation with martial_gautam present. Meta holds webhooks until the app is published → plan2
- [ ] Live DM test: link code, then a Reel, caption arrives in the app

## Needs you (accounts and keys)

- [ ] Telegram bot from @BotFather (optional)
- [ ] Instagram: Meta developer app, second account switched to Professional, tester invites accepted
- [ ] Privacy-policy and data-deletion pages (GitHub Pages), needed for the Meta app to go Live
- [x] Logo: Poster picked, kit in `branding/notly/final/` (see GUIDELINES.md)
- [ ] Trademark search for "Notly"
- [ ] Set the launcher icon from `branding/notly/final/app-icon/`

## Not built yet (from the spec)

- [ ] Export / import of the whole library (acceptance criterion 15)
- [ ] Weekly digest notification ("You saved 14 things this week…")
- [ ] 100-item hand-labelled test set, then report precision / coverage / Suggested count (criterion 8: ≥90% / ≥70%)

## Not verified yet

- [x] Debug build installed and launched on Motorola Edge 50, no crash (Nov 23)
- [ ] On the phone: share from Instagram, YouTube and Chrome in airplane mode (criteria 1–4, 11)
- [ ] Search under 1 s across 10,000 items (criterion 9)
- [ ] End-to-end with the deployed Worker: DM a Reel → appears within 1 min (criterion 12); Groq failover (14)
