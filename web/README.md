# dittoSPACE web (Compose HTML spike, spec §12 proof 7)

Kotlin/JS with JetBrains Compose HTML: real DOM, no canvas. Styling is our own Material 3 token kit:
`css/tokens.css`, `css/app.css`, `css/web.css` and `css/parts.css` (the controls every screen shares), with `ui/Kit.kt` rendering the component classes.

What is in the spike:
- Sign-in with Google or GitHub (Firebase Auth popup), then `POST /api/session` for the allow-list check and
  the `member` claim (spec §3.1). Non-members see only "Not on the member list".
- One Firestore listener, on `boards/{project}` (spec §2.5). The item view does one `getDoc` of `items/{id}`;
  the people directory is one `getDoc` of `sys/people`.
- Backlog list (state groups as cards), board (lanes), item view (timeline, reactions, sidebar).
- Responsive from xs: rail on desktop, `[ ]` logo toggles the labelled sidebar; bottom bar and drawer on phones.
- Ctrl+Space or `/` palette (actions + item search from the loaded board), `?` cheat sheet, `g b`, `g k`,
  `[`, `j`/`k`, `Enter`/`o`, `y`, `Shift+G`, `Backspace`, `Esc`. Theme switch only in the user menu.
- Backlog filter bar (`priority:P0..P1 model:opus risk:kernel tag:login -tag:x assignee:me`), priority strip, chips and sort, kept per browser. Enum and free tags (spec §2.12) on rows, cards and the item.
- Data goes through `DataSource` (Data.kt): Firestore, or the sample Example CAD backlog (SampleData.kt) when the project has no board doc yet. Writes (reactions, comments, state) wait for the web API; the sample applies them in memory.
- Markdown is shown as on GitHub everywhere (Markdown.kt: micromark with GitHub Flavored Markdown, plus notes, footnotes, emoji codes, math and
  Mermaid diagrams). Code colours, emoji, math and diagrams are separate script files that load when a text uses them (MarkdownExtras.kt).
- `demo: true` in config.js: no sign-in, sample data (local previews only; the backend never serves it).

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
`alex@example.com` with Google to get in, any other address to see the refusal.
Headless check: `NODE_PATH=$(npm root -g) node proof7.cjs` (Playwright; signs in through the emulator's
id-token path because the popup loads apis.google.com).

## Page test

After `jsBrowserDistribution`, `node web/test/pages.mjs` opens every page in Chrome on a desktop and a phone screen, with example
data that has odd values in it (`web/test/data.mjs`), and fails on any error. It needs Node 22 and Chrome, nothing else. With
`--signed-in` it signs in through the emulators above. A new page or API path goes in there too.

`node web/test/dialogs.mjs` works the dialogs, menus and settings fields with keys.
`node web/test/menus.mjs` presses beside open menus with a mouse and a finger.
`node web/test/filter-row.mjs` checks that the views, the filter and the buttons after it stand equally far apart, on a phone and on wider screens.
`node web/test/main-address.mjs` opens links at an old address of a website that has two, and checks where they lead.
`node web/test/topic.mjs` changes a channel's topic in its details.
`node web/test/archive.mjs` archives and restores a channel.
`node web/test/feedback.mjs` opens feedback sent by an application, and checks the types offered and what is submitted.

`FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 node web/test/rules.mjs` checks with the emulator above who may read which channels under
`deploy/firestore.rules`. Run it after every change to those rules.

`node web/test/drag.mjs` moves cards, backlog rows and roadmap entries with a mouse and with a finger, on a desktop and a phone screen,
and checks what is saved, also with an older server.

`node web/test/wiki.mjs` moves pages in the wiki's page list with a mouse, a finger and keys, and restores an older version of a page.

`node web/test/new-item.mjs` creates items with the new item dialog and checks the state they start in, and that they open in the dialog over the page you were on.

`node web/test/roles.mjs` gives two people another role at nearly the same time, and checks that both keep it.

`node web/test/settings.mjs` edits, removes and restores a person and a project in Settings, sets what its repositories do there, and checks that nobody without the permissions is offered it.

`node web/test/buttons.mjs` adds, changes, moves, removes and hides workspace buttons in Settings and on Overview, and edits a roadmap entry's description.

`node web/test/visitor.mjs` opens the pages as a visitor, who may only read and send in items, and checks that nothing else is offered. A new action goes in there too.

`node web/test/edit.mjs` ticks boxes in an item's description, and edits an item, the laws and a wiki page in the Live editor, and checks what is saved.

`node web/test/chat.mjs` types chat messages key by key, and checks the formatting shown in the box and the markdown that is sent.

`node web/test/scroll.mjs` scrolls every board column, and the board, with the middle mouse button.

## Results, 2026-12-15 (cloud container, headless Chromium; re-run after the Compose 1.13 upgrade)

| Check | Result |
|---|---|
| Item titles in `document.body.innerText` (board and item view) | pass, desktop 1280x800 and Pixel 7 |
| Non-member refused | pass |
| j/k/Enter, Ctrl+Space palette, `[` sidebar, user-menu theme | pass |
| Compact layout: bottom bar, drawer, one-column item | pass (emulated Pixel 7) |
| Google and GitHub popup on the Cloud Run domain, Chrome and Edge, third-party cookies blocked | **not run**: needs a real Firebase project and deploy  |
| Phone browser on a real device | **not run** |

Bundle size, production build (`jsBrowserDistribution`):

| File | Raw | gzip -9 |
|---|---|---|
| app.js (Kotlin + Compose runtime + Firebase Auth + Firestore) | 1,589,630 B (1.52 MiB) | 454,281 B |
| css (tokens + app + web) | 51,540 B | 10,987 B |
| font.css (Roboto Flex, inline woff2) | 79,318 B | 60,038 B |

app.js is under the 1.76 MB raw limit. The Compose 1.13 upgrade added about 119 KB raw
(46 KB gzip) over the 1.7.3 build (1,470,650 B), all from the newer androidx Compose runtime. A Compose-only build without Firebase was
366 KB raw, so roughly 1.1 MB of app.js is the Firebase JS SDK (Firestore is most of it, by source map).

## Versions and why

- Compose HTML **1.13.0** with Kotlin **2.5.0** and kotlinx-coroutines 1.11.0 (current stable on
  2026-12-15). The Compose runtime comes from Google Maven (`google()` in settings.gradle.kts), so the build
  needs dl.google.com / maven.google.com. Bump Kotlin and Compose together: Kotlin 2.5 with the old runtime
  1.7.3 crashed at startup (ClassCastException in the snapshot system). No app code changed in the upgrade.
- Firebase JS SDK 13.5.1, modular imports (`firebase/app`, `firebase/auth`, `firebase/firestore`) only.
- `config.js` carries the Firebase web config and the emulator block; the backend serves the production one.

## Publish

Firebase Hosting serves the bundle. It sends `/api/**`, `/companion/**`, `/events/**`, `/img/**` and `/items/**` to the Cloud Run
service. `/mcp` and OAuth stay on the Cloud Run address, because the OAuth metadata names that address
(`DS_PUBLIC_URL`). Hosting itself is a global CDN, with no region setting.

Settings come from `~/.dittospace/deploy.yaml` (see `deploy/deploy.example.yaml`).

```sh
./gradlew jsBrowserDistribution
gcloud auth print-access-token | node deploy/hosting.mjs
```

Hosting forwards only a cookie named `__session` to Cloud Run
[V: https://firebase.google.com/docs/hosting/manage-cache], so the session cookie has that name.
