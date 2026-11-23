# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

Young Indian users who save a lot of Instagram Reels, YouTube videos and Shorts, articles and screenshots, then can't find them again. They save in a few seconds while scrolling, from inside other apps, often one-handed on the move. They come back later with a vague memory ("that paneer recipe reel", "the video about SIPs") and need it found fast. Content is often Hindi or Hinglish; the interface is English.

First users are the founder and friends; the app is built so anyone can install it with no setup.

## Product Purpose

Notly is a personal library for everything a person saves from their phone. Saving is instant and never lost; Notly then fetches details, sorts each item into a category, and makes everything searchable, including text inside screenshots. Success: a saved thing is found again in seconds, and most items are sorted without the user doing anything.

## Positioning

One library across Instagram, YouTube, the web, Telegram, the desktop browser and screenshots, sorted automatically and honestly: Notly only files an item on its own when the evidence is strong, and asks when it isn't. A chat assistant answers from the user's own saves only.

## Operating Context

- Saving: Android share sheet (Share › Notly, optional hint), a Quick Settings "Save copied" tile, Telegram bot, desktop bookmarklet, and DMing a Reel to the shared Notly Instagram account.
- Finding: library list with platform and category filters, full-text search (titles, captions, descriptions, OCR text), a chat assistant over the library.
- Sorting review: a short "items to sort" pass and ✓/✗ on suggestions; corrections teach rules.
- Backend: one shared Cloudflare Worker for every install (per-install tokens, daily limits); AI via Groq with Workers AI fallback.

## Capabilities and Constraints

- Kotlin + Jetpack Compose, Material 3, minSdk 26. Room database on the phone is the source of truth; works offline except fetching details, AI, chat and collectors.
- Instagram collector: one shared professional account; users link by a one-time code. Public use requires Meta App Review; until approved only accounts added as testers can use it.
- Chat answers only from the user's library. Only the matching items' titles, captions and descriptions are sent to the AI; screenshot (OCR) text never leaves the phone.
- Free tiers bound usage (YouTube 10k units/day overall, Groq/Workers AI limits); daily per-install caps exist.
- 51 categories in 12 top-level groups (assets/categories.json); the user corrects them over time.

## Evidence on Hand

- Spec: "Personal Knowledge Library — Extended Spec & Risk Review" (founder's PDF).
- No users, testimonials, metrics or store listing yet; none may be invented.
- No logo or brand assets yet; an untracked `branding/` folder exists in the repo, contents unreviewed.

## Product Principles

1. Saving never fails and never waits on the network.
2. Honest sorting: file only on strong evidence, otherwise ask; never guess to look smart.
3. Find it in seconds: search and chat are the front door, not an afterthought.
4. Private by default: send the least text needed, never screenshot text, and say plainly what leaves the phone.
5. Zero setup for people who install it.

## Accessibility & Inclusion

Android accessibility as standard: TalkBack labels on every control, 48dp touch targets, system font scaling up to 200% without clipping, WCAG AA contrast, dark theme. Many users are on mid-range phones and patchy mobile data.
