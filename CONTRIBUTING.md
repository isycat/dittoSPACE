# Contributing

Thank you for helping. For anything bigger than a small fix, open an issue first, so that nobody does work that can't be used.

## The first rule

dittoSPACE is a general product for anyone, for people first and robots second. Before you send a change, check that it makes sense to a team that uses no robots, and that nothing of one team or person is in the code, default settings, texts or examples. Those belong in configuration.

## Build and test

You need JDK 21. The first build downloads the Kotlin/Native compiler.

```sh
./gradlew :server-core:linuxX64Test :server-ai:linuxX64Test       # on Linux
./gradlew :server-core:mingwX64Test :server-ai:mingwX64Test :companion:mingwX64Test   # on Windows
./gradlew :web:jsBrowserDistribution        # the web app
```

`web/README.md` tells how to run the web app against local emulators. No cloud project is needed.

## Build the companion

With JDK 21. The web app comes first, because it is built into the program:

```sh
./gradlew :web:jsBrowserDistribution
./gradlew :companion:linkReleaseExecutableMingwX64   # on Windows: companion/build/bin/mingwX64/releaseExecutable/dittospace-companion.exe
./gradlew :companion:packMacos                       # on a Mac: companion/build/release/dittospace-companion-macos-arm64.zip
./gradlew :companion:packLinux                       # on Linux: companion/build/release/dittospace-companion-linux-x64.tar.gz
```

A release tag builds, signs and publishes all three (`.github/workflows/deploy.yml`). To only check that they build, run the workflow "Companion" by hand.

A build of your own never updates itself. To run only the local server, without the tray icon, add `--serve-local`.

## Send a change

- Open pull requests against `dev`.
- A pull request that belongs to an item in a dittoSPACE names it in its title, like `CAD-12`. If you have write access, the item links to it, and moves to review once the pull request is not a draft.
- Keep credentials, private addresses and real names out of code, tests and screenshots. Use `example.com` and made-up names.
- Your contribution is licensed under the GNU Affero General Public License v3.0, like the rest of the project.
