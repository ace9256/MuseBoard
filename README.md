# MuseBoard

A desk-terminal canvas for an old Android phone (built for a Galaxy S8,
Android 9, used in **landscape**). The standby screen is a full-screen
WebView. Muse pushes arbitrary HTML layouts to it — today's todo,
tomorrow's live, weather, quota, anything — and the last layout
persists until replaced. Voice calls and "Hey Muse" wake word work
through the Muse gadget protocol.

## How it works

- **Canvas**: `board.show {html}` gadget command renders the HTML
  full-screen in a WebView (JavaScript on, inline CSS/JS). The HTML
  is saved to `files/board.html` and restored on restart.
  `board.clear` returns to the standby screen.
- **Standby is HTML too** (v0.1.6): clock/date, weather card
  (default 板橋区， region in settings), schedule, animated avatar
  disc, signal frame and the destination nameplate all live in the
  page, not in native views. Restyling the standby = pushing new
  HTML with `board.show`; no APK build/install. Native code feeds
  live data into any page that defines `window.__mbData(d)`:
  `d = {frameColor, avatarSrc, avatarVisible, avatarVw,
  weather:{region,current,condition,high,low,precip,warning},
  schedule:[string], nameplate:{show,text}}`. `avatarSrc` is a
  `file://` clip (synced idle/waking/working by call phase, else
  the bundled idle extracted to filesDir); the page plays it in a
  muted looping `<video>`. The clock is a JS timer in the page.
  Keep standby content inside the safe frame (S8 curved edges:
  ~5vh top/bottom, ~2.5vw sides) and clear of the native bottom
  chrome row (~24vh bottom padding).
- **Pinned note**: `display.card {text}` pins a short note over the
  canvas (empty string clears).
- **Health**: `echomuse.health` reports SDK version, uptime, memory,
  wake-word status. `sound.play` plays an MP3 from the VM.
- **Voice**: tap 🎙 or say "Hey Muse" for a realtime voice call with
  live captions; 結束通話 ends it.
- **Settings**: ⚙ button (bottom right) — SDK token entry, BLE
  pairing, wake-word toggle, clear board.

### Board layout guidance (landscape baseline)

Target screen: Galaxy S8 landscape, 2960×1440 (~18.5:9), physical
height only ~68 mm. Design landscape-first:

- Size type with `vh` units (height is the scarce dimension), not `vw`.
- No scrolling: `overflow:hidden`, everything visible at a glance.
- Dark background, large type — readable from ~1 m at a desk.
- Inline everything (CSS/JS in the document); no external requests
  needed. A `<meta name="viewport" content="width=device-width, initial-scale=1">`
  keeps scaling predictable.
- Portrait still renders, but is not the design baseline.

Example board Muse might push:

```html
<!DOCTYPE html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
  body{margin:0;background:#0b0b14;color:#fff;font-family:sans-serif;
       height:100vh;overflow:hidden;display:flex;align-items:center;
       justify-content:space-around}
  .big{font-size:22vh;font-weight:200}
  .item{font-size:9vh;margin:2vh 0}
  .dim{color:#9aa}
</style></head><body>
  <div><div class="big">21:40</div><div class="dim" style="font-size:7vh">12月24日 星期四</div></div>
  <div>
    <div class="item">聽日 18:00 なるみや 横浜</div>
    <div class="item dim">15:00 IMI 結果</div>
  </div>
</body></html>
```

## Install & pair

1. Install `museboard.apk` on the phone (allow unknown-source install).
   Grant microphone + location permissions. Disable battery
   optimization for the app so Samsung does not kill wake-word
   listening. Keep it plugged into USB power.
2. Get an SDK token from gadgets.muse.ai, enter it under ⚙ 設定.
3. Tap 開始配對， then in the phone Muse app:
   Settings → Devices → Developer mode → Allow community devices →
   Add Device → select the `MuseGadgetXXXXXX` name shown in settings.
4. The canvas shows the default clock. Muse can now push boards
   with `board.show`.

Note: MuseBoard is a separate app from echo-muse (different package
`jp.szeto.museboard`); it needs its own pairing. The same SDK token
can pair multiple devices.

## Build

Requires JDK 17 + Android SDK (platform 35). Dependencies come from
Google Maven, Maven Central, and JitPack (muse-gadget-android
v0.1.0). `minSdk 26` so it installs on Android 9; the SDK libraries
declare minSdk 30 and are force-included via `tools:overrideLibrary`
— API 30+ calls in app code are version-guarded (immersive
fullscreen has an API 28 fallback).

```bash
./gradlew assembleDebug
```

## Credits / license

MuseBoard is derived from
[echo-muse](https://github.com/nuitsjp/echo-muse) by Atsushi Nakamura
(nuitsjp) and the Kurenai-Taka fork, which implement the Muse gadget
protocol (BLE pairing, Noise link, realtime voice, wake word) on
Android. Their code is MIT licensed; see `LICENSE` and
`THIRD_PARTY_NOTICES.md`. MuseBoard replaces the standby UI with the
WebView canvas and adds the `board.show`/`board.clear` commands.
