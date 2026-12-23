# Peergos for Android

## Verifying the APK

The `peergos.apk` of each [release](https://github.com/Peergos/web-ui/releases) is signed with the same
certificate. Its SHA-256 fingerprint is

    2C:5B:61:53:7D:0B:18:C8:E8:58:CC:F3:F4:85:A8:B0:FA:34:50:B6:17:C6:21:1D:18:50:77:78:1F:26:F0:30

which an app such as AppVerifier shows, or

    apksigner verify --print-certs peergos.apk

## Peergos.jar

`app/libs/Peergos.jar` is not checked in. It is built from the `web-ui`
submodule, which in turn builds the `peergos` submodule nested inside it, and
then stripped of the entries Android can't use (see `prepare-jar.sh`).

A normal build produces it automatically, so a fresh clone only needs:

    ./gradlew assembleDebug

To drive it explicitly:

    ./gradlew peergosJar        # build it from the commit web-ui is pinned to
    ./gradlew updatePeergosJar  # fast-forward web-ui to upstream first, then rebuild
    ./gradlew initWebUi         # just check out the submodules
    ./gradlew updateWebUi       # just fast-forward web-ui to upstream

The jar records the web-ui commit it came from in its manifest, so the slow ant
build is skipped whenever the existing jar already matches the submodule's HEAD.
After `updatePeergosJar`, commit the new `web-ui` submodule pointer.

### Requirements

`ant`, and a JDK 25 or newer for the server build (it needs the final
`java.lang.foreign` API) - separate from the JDK 21 Gradle and AGP run on.
Gradle finds it automatically if it is in a standard location; otherwise point
at it with `-Ppeergos.jdk=/path/to/jdk` or `PEERGOS_JDK` in the environment.
