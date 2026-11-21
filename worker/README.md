# Notly Worker

Free Cloudflare Worker for Notly: AI sorting (Groq first, Workers AI as backup), the Telegram collector, the desktop bookmarklet, and the Instagram webhook spike. It stays on the free plan, so don't add a card.

Tests: `npm test` (Node 24, no dependencies).

## Deploy (one time)

Run these from `worker/`. You need the Wrangler CLI, which `npx` downloads.

1. `npx wrangler login`
2. `npx wrangler d1 create notly`: paste the printed `database_id` into `wrangler.toml`.
3. `npx wrangler d1 execute notly --remote --file=schema.sql`
4. Set the secrets. Each command prompts for the value. For the random ones, `openssl rand -hex 24` gives a good value.
   ```
   npx wrangler secret put APP_TOKEN       # random, also goes into Notly › Settings
   npx wrangler secret put SAVE_TOKEN      # random, used by the bookmarklet only
   npx wrangler secret put GROQ_API_KEY    # console.groq.com › API Keys; turn on Zero Data Retention in Data Controls
   npx wrangler secret put TG_BOT_TOKEN    # from @BotFather
   npx wrangler secret put TG_SECRET       # random, Telegram sends it back on every webhook
   npx wrangler secret put TG_SETUP_CODE   # random, used once to claim the bot
   ```
5. `npx wrangler deploy`. This prints your Worker address, `https://notly.<you>.workers.dev`.
6. Point Telegram at the Worker:
   ```
   curl "https://api.telegram.org/bot<TG_BOT_TOKEN>/setWebhook" \
     -d url=https://notly.<you>.workers.dev/telegram \
     -d secret_token=<TG_SECRET> -d 'allowed_updates=["message"]'
   ```
7. Claim the bot by opening `https://t.me/<your_bot>?start=<TG_SETUP_CODE>` and pressing Start. Messages from anyone else are ignored.
8. In Notly › Settings, enter the Worker address and the `APP_TOKEN`, then tap **Test connection**.

## Bookmarklet

Make a browser bookmark whose address is the line below, with your Worker address and `SAVE_TOKEN` filled in:

```
javascript:window.open('https://notly.<you>.workers.dev/save?t=<SAVE_TOKEN>&url='+encodeURIComponent(location.href)+'&title='+encodeURIComponent(document.title),'notly','width=420,height=200')
```

## Models

`GROQ_MODEL` and `CF_MODEL` are in `[vars]` in `wrangler.toml`. When Groq retires a model, change the name there and run `npx wrangler deploy`. Sorting doesn't stop in the meantime: Workers AI takes over, and the phone's own rules run underneath both.

## Instagram spike (Phase 4 gate)

1. Set two more secrets: `npx wrangler secret put IG_VERIFY_TOKEN` and `npx wrangler secret put IG_APP_SECRET`.
2. In the Meta app, set the webhook to `https://notly.<you>.workers.dev/ig` with that verify token, and subscribe to `messages`.
3. Run `npx wrangler tail`.
4. DM three Reels and one post to the collector account. If `ig event` lines arrive with captions, Phase 4 can go ahead.
