# Plan 3: fetch the inbox whenever Notly comes to the front

## Problem

A Reel sent to notly.save reached the server (03:38) but only showed up after the
app restarted (03:43). The inbox is fetched from `Pipeline.resume`, which runs in
`MainActivity.onCreate`, plus every 15 minutes. Switching back from Instagram to a
Notly still in memory doesn't run `onCreate`, so nothing was fetched. (There is no
pull-to-refresh in the app; my earlier "pull down to refresh" instruction was wrong.)

## Change

`MainActivity.onStart()` calls `Backend.schedule(this)`. It enqueues the one-shot
inbox fetch with `ExistingWorkPolicy.KEEP`, so the extra call after `onCreate` is a
no-op and repeated app switches never stack up fetches. Skipped: a pull-to-refresh
gesture; opening the app already covers it.

## Verify

- [x] `./gradlew installDebug` builds and installs (03:48)
- [x] Leave Notly open in the background, share a Reel to notly.save, switch back:
      Worker log shows `GET /inbox` + `POST /inbox/ack` within seconds, Reel in library
      → Reel at the Worker 03:49:32, fetched + acked 03:49:46 on switching back
