# Mika — Ghost build

Mika is the "hands" for Ghost on your phone. Ghost is the brain; this app
reads your phone's screen and taps, types and scrolls on the **main screen**
— no background screen, no virtual display. That is why it works on
**Android 10+** (including Android 11), where upstream Mika's background
screen needs Android 12+.

Free and open source. No paid service anywhere: the bridge is a free
Cloudflare Worker + free KV.

## How it works

1. **Phone app** (`app/`): a small Kotlin app with an Accessibility Service.
   It reads the screen and performs taps, typing, scrolls, back/home, and
   opening apps — on the main screen, like a person.
2. **Bridge** (`worker/`): a Cloudflare Worker + KV. Ghost posts a command,
   the phone polls every ~3s, executes it, and posts the result + a fresh
   screen snapshot back.
3. **Ghost**: tells the phone what to do and reads the screen back here.

## Setup (phone)

1. Install the APK from GitHub Actions (artifact `mika-debug-apk`).
2. Open Mika. Copy the **Device ID** and send it to Ghost.
3. Ghost gives you a **Worker URL** and a **Key**. Paste both in the app,
   tap Save.
4. Tap "Accessibility me Mika ON karo" and turn Mika on.
5. Tap "Bridge START karo". Ghost can now drive your phone's apps.

Turn the bridge OFF (or Accessibility OFF) any time to stop Ghost's control.

## Commands (Ghost -> phone)

```json
{"id": "1", "action": "tap_text", "text": "Settings"}
{"id": "2", "action": "tap", "x": 540, "y": 1200}
{"id": "3", "action": "type", "text": "hello"}
{"id": "4", "action": "scroll_down"}
{"id": "5", "action": "scroll_up"}
{"id": "6", "action": "back"}
{"id": "7", "action": "home"}
{"id": "8", "action": "open_app", "package": "com.gifot.vchat"}
{"id": "9", "action": "wait", "ms": 2000}
{"id": "10", "action": "screen"}
```

## Deploy the bridge (one time)

```bash
cd worker
npx wrangler kv namespace create MIKA_KV
# paste the returned id into wrangler.toml
npx wrangler secret put WORKER_KEY
npx wrangler deploy
```

## Build the APK

Push to `main` — GitHub Actions builds `app-debug.apk` automatically
(artifact `mika-debug-apk`). No local Android SDK needed.
