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

## Updating an existing deployment

When `migrations/` gains a file, run it once against the live database before deploying (new databases get it from `schema.sql`):

```
npx wrangler d1 execute notly --remote --file=migrations/0002_instagram.sql
npx wrangler deploy
```

## Instagram: share Reels by DM

People share a Reel to one shared Notly Instagram account; it lands in their library with its caption. Each person links once in Notly › Settings › Connect Instagram by sending a code (`NOTLY-XXXXXX`) to that account.

1. Make an Instagram professional account for Notly (Creator or Business), for example `notly.saves`.
2. At developers.facebook.com, create an app with the **Instagram API with Instagram Login** product and add that account.
3. Under Webhooks, set the callback to `https://notly.<you>.workers.dev/ig`, the verify token to a random value, and subscribe to `messages`.
4. Set the secrets and the username:
   ```
   npx wrangler secret put IG_APP_SECRET      # App settings › Basic › App secret
   npx wrangler secret put IG_VERIFY_TOKEN    # the random value from step 3
   ```
   In `wrangler.toml`, set `IG_USERNAME` to the account name without the @, then `npx wrangler deploy`.
5. Test: run `npx wrangler tail`, link your own phone, and share a Reel to the account. Each `ig event` line shows the payload's shape (lengths, never the words). If captions arrive, the parser's assumed shape holds; if the shape differs, update `instagramEvents` in `src/index.js`.

Until Meta approves the app through App Review (Advanced Access for `instagram_business_manage_messages`), only Instagram accounts added to the app as testers can link. Public use needs that review: a privacy policy URL and a screen recording of the flow.
