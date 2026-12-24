# Java test

A small jar that shows whether a PC can run a Java build of the companion. It is for PCs that block the
companion's `.exe`. It brings no `.exe` or `.dll` of its own and unpacks none.

It checks what the companion needs: a tray icon, a notification, the credential store and a local web server.
The credential it saves is a random value, which it deletes again.

- Start it: open `dittospace-java-test.jar`, or run `java -jar dittospace-java-test.jar`.
- Without a window: `java -jar dittospace-java-test.jar --check` prints the results and exits, with 0 if all passed.
- Build it: `./gradlew -p tools/java-check jar`, from the root of the repository. It needs JDK 25 installed.

The jar needs Java 8 or newer. The credential store check needs Java 22 or newer.
