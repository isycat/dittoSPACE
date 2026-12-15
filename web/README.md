# dittoSPACE web (Compose HTML spike, spec §12 proof 7)

Kotlin/JS with JetBrains Compose HTML: real DOM, no canvas. Styling is our own Material 3 token kit:
`css/tokens.css` and `css/app.css` are copied unchanged from `docs/mockups/` (re-copy them when the mockups
change), `css/web.css` holds the few additions the app needs, and `ui/Kit.kt` renders the same class names.

What is in the spike:
- Sign-in with Google or GitHub (Firebase Auth popup), then `POST /api/session` for the allow-list check and
  the `member` claim (spec §3.1). Non-members see only "Not on the member list".
- One Firestore listener, on `boards/{project}` (spec §2.5). The item view does one `getDoc` of `items/{id}`;
  the people directory is one `getDoc` of `sys/people`.
- Backlog list (state groups as cards), board (lanes), item view (timeline, reactions, sidebar).
- Responsive from xs: rail on desktop, `[ ]` logo toggles the labelled sidebar; bottom bar and drawer on phones.
- Ctrl+Space or `/` palette (actions + item search from the loaded board), `?` cheat sheet, `g b`, `g k`,
  `[`, `j`/`k`, `Enter`/`o`, `y`, `Shift+G`, `Backspace`, `Esc`. Theme switch only in the user menu.
- Not in the spike: any write (assign, state, reactions, comments), chat, the other screens.

## Run locally (no Firebase project needed)

Needs JDK 17+ and Node 20+.

```sh
npm i -g firebase-tools            # once
cd web
./gradlew jsBrowserDistribution     # bundle -> build/dist/js/productionExecutable
cd emulator && npm install
npm run emulators                   # Auth :9099 + Firestore :8080, project demo-dittospace (terminal 1)
npm run seed                        # board, items, people (terminal 2)
npm run serve                       # http://127.0.0.1:8787  bundle + /api/session stub
```

`members.yaml` is the dev allow-list. The emulator's sign-in popup lets you type any account: use
`ella@example.com` with Google to get in, any other address to see the refusal.
Headless check: `NODE_PATH=$(npm root -g) node proof7.cjs` (Playwright; signs in through the emulator's
id-token path because the popup loads apis.google.com).

## Results, 2026-12-15 (cloud container, headless Chromium)

| Check | Result |
|---|---|
| Item titles in `document.body.innerText` (board and item view) | pass, desktop 1280x800 and Pixel 7 |
| Non-member refused | pass |
| j/k/Enter, Ctrl+Space palette, `[` sidebar, user-menu theme | pass |
| Compact layout: bottom bar, drawer, one-column item | pass (emulated Pixel 7) |
| Google and GitHub popup on the Cloud Run domain, Chrome and Edge, third-party cookies blocked | **not run**: needs a real Firebase project and deploy (owner decision) |
| Phone browser on a real device | **not run** |

Bundle size, production build (`jsBrowserDistribution`):

| File | Raw | gzip -9 |
|---|---|---|
| app.js (Kotlin + Compose runtime + Firebase Auth + Firestore) | 1,470,650 B (1.40 MiB) | 408,374 B |
| css (tokens + app + web) | 51,540 B | 10,987 B |
| font.css (Roboto Flex, inline woff2) | 79,318 B | 60,038 B |

app.js is under the 1.76 MB raw accepted in owner ruling E11. A Compose-only build without Firebase was
366 KB raw, so roughly 1.1 MB of app.js is the Firebase JS SDK (Firestore is most of it, by source map).

## Versions and why

- Compose HTML **1.7.3** with Kotlin **2.1.21**. Compose 1.8 and later pull `androidx.compose.runtime` from
  Google Maven (dl.google.com), which this build environment cannot reach. Kotlin 2.5 with runtime 1.7.3
  crashes at startup (ClassCastException in the snapshot system), so Kotlin stays on 2.1.x until the
  Compose bump. Moving to Compose 1.13 + Kotlin 2.4/2.5 should need no code changes [I].
- Firebase JS SDK 13.5.1, modular imports (`firebase/app`, `firebase/auth`, `firebase/firestore`) only.
- `config.js` carries the Firebase web config and the emulator block; the backend serves the production one.
