---
name: MuseBoard
colors: { base: "#14100E", surface: "#211A16", ink: "#F5EDE3", muted: "#C4B096", accent: "#FFB43A" }
typography: { display: {fontFamily: "Noto Sans TC / Noto Sans JP", fontWeight: 600}, body: {fontFamily: "Noto Sans TC / Noto Sans JP"} }
rounded: { sm: 8px, md: 12px, pill: 24px }
spacing: { xs: 4px, sm: 8px, md: 16px, lg: 24px, xl: 32px }
---

## Overview
A VTuber/live desk terminal lying landscape (Galaxy S8, 2960×1440)
in front of Szeto's monitor. One job per screen: standby tells the
time/date and that Muse is listening; call shows phase + mic level.
Identity from the subject's materials: live-house stage black and
penlight amber — not gaming purple, not a gradient wash.

## Colors (contrast on base, computed WCAG)
- base #14100E warm stage black; surface #211A16 raised controls.
- ink #F5EDE3 (16.3:1), muted #C4B096 (9.0:1) secondary text.
- accent #FFB43A penlight amber (10.7:1): the ONE accent — primary
  action (講嘢 button), mic meter fill when live, warning bar.
  Never decoration-only elsewhere; state colour only. The standby
  divider is muted #4A3A2C and thin — amber divider + amber button
  collided on device (2026-12-24), so structure stays quiet and
  amber means action/live only.

## Typography
Noto Sans TC first (Cantonese), JP fallback; tabular numerals for
the clock. Landscape scale in vh: clock 36vh hero, date 11vh,
weekday 9vh, hint 6vh. Native chrome 12–24sp, 4-base spacing,
touch targets ≥48dp.

## Layout
Standby is pushed HTML (v0.1.6), not native views: lake background +
shade native behind a transparent page; in the page, brand/clock/date/
weather card/schedule left, animated avatar disc right, signal frame
inside the S8 curved-edge safe inset (5vh top/bottom, 2.5vw sides),
bottom padding 24vh clearing the native chrome row (status + mic
meter left, 講嘢 centre primary, 設定 right). Avatar disc is square,
`min(32vw, 52vh)`, so it can never cross the frame or the chrome.
Weather card always renders (default 板橋区； 「天気取得中…」 until
data lands) — a card that only appears after a successful fetch
reads as "not added". Layout changes ship by `board.show` push
using the `window.__mbData` contract in README, never by APK.

## Do / Don't
- Do keep pushed boards (board.show HTML) on these tokens.
- Don't reintroduce purple/blue gradients or #0B0B14-style tinted
  near-black with grey-blue text (v0.1's look, rejected on device).
