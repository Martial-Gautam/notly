# Notly Worker

One free Cloudflare Worker that every Notly install shares. It handles AI sorting (Groq first, Workers AI as backup), YouTube details, the Telegram bot, the desktop bookmarklet and the Instagram webhook spike. You set it up once. People who install the app need no setup: each install registers itself and gets its own token.

Daily limits per install and overall (`LIMITS` in `src/index.js`) keep usage inside the free tiers. Don't add a card.

Tests: `npm test` (Node 24, no dependencies).

## Deploy (one time)

Run these from `worker/` in your own terminal. Type secret values only into the prompts, never into a chat.

1. `npx wrangler login`
2. `npx wrangler d1 create notly`. Copy only the printed `database_id` into `wrangler.toml`. Keep `binding = "DB"`, even though Wrangler suggests `"notly"`: the code reads `env.DB`.
3. `npx wrangler d1 execute notly --remote --file=schema.sql`
4. In `wrangler.toml`, set `TG_BOT_USERNAME` to your bot's username from @BotFather, without the @.
5. Set the secrets. Each command prompts for the value.
   ```
   npx wrangler secret put GROQ_API_KEY      # console.groq.com › API Keys; turn on Zero Data Retention in Data Controls
   npx wrangler secret put YOUTUBE_API_KEY   # Google Cloud key: API restriction YouTube Data API v3, application restriction None
   npx wrangler secret put TG_BOT_TOKEN      # from @BotFather
   npx wrangler secret put TG_SECRET         # random: openssl rand -hex 24
   ```
6. `npx wrangler deploy`. This prints the Worker address, `https://notly.<you>.workers.dev`.
7. Check it: open `https://notly.<you>.workers.dev/health`. Every value should say `true`.
8. Point Telegram at the Worker:
   ```
   curl "https://api.telegram.org/bot<TG_BOT_TOKEN>/setWebhook" \
     -d url=https://notly.<you>.workers.dev/telegram \
     -d secret_token=<TG_SECRET> -d 'allowed_updates=["message"]'
   ```
9. Put the Worker address in `gradle.properties` as `notly.workerUrl=https://notly.<you>.workers.dev`, then build and install the app.

After that, anyone with the app can use AI sorting and YouTube details automatically. **Connect Telegram** and the bookmarklet are in Notly › Settings.

## Models

`GROQ_MODEL` and `CF_MODEL` are in `[vars]` in `wrangler.toml`. When Groq retires a model, change the name there and run `npx wrangler deploy`. Sorting continues in the meantime: Workers AI takes over, and the phone's own rules run underneath both.

## Instagram spike (Phase 4 gate)

1. Set two more secrets: `npx wrangler secret put IG_VERIFY_TOKEN` and `npx wrangler secret put IG_APP_SECRET`.
2. In the Meta app, set the webhook to `https://notly.<you>.workers.dev/ig` with that verify token, and subscribe to `messages`.
3. Run `npx wrangler tail`.
4. DM three Reels and one post to the collector account. If `ig event` lines arrive with captions, Phase 4 can go ahead.
