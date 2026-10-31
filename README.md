# NearCall

Offline chat and calls over Bluetooth / Wi-Fi Direct. No SIM, no internet.
Same app format as your other APKs: native Kotlin shell + WebView UI in `app/src/main/assets/www`.

## Build the APK (GitHub Actions, like your other apps)
1. Create a new GitHub repo and upload everything in this folder (keep `.github/workflows/build.yml`).
2. Open the Actions tab, run "Build NearCall APK" (or just push).
3. Download the `NearCall-apk` artifact, unzip, install `app-release.apk` on two phones.

## Test it
- Install on 2 phones, allow Bluetooth / Nearby devices, microphone and notifications.
- Create a name and 11-digit number on each. Keep the phones within a few metres at first.
- People tab shows who is nearby. Tap to chat or call, or type a number in Dial.
- With 3 phones in a line (A - B - C, A and C out of range of each other), A can message C through B.

## Files
- `MeshService.kt`  mesh node: connections, flooding + learned routes, store-and-forward, calls, voice
- `MainActivity.kt` WebView shell and the `AndroidNative` bridge
- `assets/www/`     the UI (index.html, app.js), Inter + Naskh fonts, English/Urdu

## Known limits (v1)
- Android only; needs Google Play Services (Nearby Connections).
- Messages are encrypted per Bluetooth link by Nearby, but relays can read them. End-to-end encryption is the next step.
- Voice is best on 1-2 hops. Each phone keeps at most 6 links.
- Two phones choosing the same number both receive its messages (the app warns when it sees a duplicate).
- Not tested on real devices yet: expect to fix small things on first run.
