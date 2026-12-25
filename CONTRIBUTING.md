# Contributing

Thank you for helping. For anything bigger than a small fix, open an issue first, so that nobody does work that can't be used.

## The first rule

dittoSPACE is a general product for anyone, for people first and robots second. Before you send a change, check that it makes sense to a team that uses no robots, and that nothing of one team or person is in the code, default settings, texts or examples. Those belong in configuration.

## Build and test

You need JDK 21. The first build downloads the Kotlin/Native compiler.

```sh
./gradlew literalCheck                      # no values of one installation in the code
./gradlew :server-core:linuxX64Test :server-ai:linuxX64Test       # on Linux
./gradlew :server-core:mingwX64Test :server-ai:mingwX64Test :companion:mingwX64Test   # on Windows
./gradlew :web:jsBrowserDistribution        # the web app
```

`web/README.md` tells how to run the web app against local emulators. No cloud project is needed.

## Build the companion

On Windows, with JDK 21. The web app comes first, because it is built into the exe:

```sh
./gradlew :web:jsBrowserDistribution
./gradlew :companion:linkReleaseExecutableMingwX64
companion/build/bin/mingwX64/releaseExecutable/dittospace-companion.exe
```

A build of your own never updates itself. To run only the local server, without the tray icon, add `--serve-local`.

## Send a change

- Open pull requests against `dev`.
- Keep credentials, private addresses and real names out of code, tests and screenshots. Use `example.com` and made-up names.
- Your contribution is licensed under the GNU Affero General Public License v3.0, like the rest of the project.
