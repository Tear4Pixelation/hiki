# The iOS app

iPhone and iPad, iOS 16 and later. Bundle ID `de.gipflig.hiki` (Android's is `io.hiki`), team `N3X8XH24MK`.

## Parts

| Where | What |
|---|---|
| `core`, `storage`, `app` | Targets `iosArm64` (devices) and `iosSimulatorArm64`. All of `commonMain` is shared. |
| `app/src/iosMain` | The entry point (`IosHiki.kt`: `MainViewController`, the process-wide session) and the platform parts. |
| `iosApp/` | The Xcode project: a SwiftUI window around `MainViewController`, icon, Info.plist, privacy manifest. A build phase runs `:app:embedAndSignAppleFrameworkForXcode`, which builds the static framework `HikiShared`. |
| `.github/workflows/ios.yml` | Builds, simulator screenshots and TestFlight uploads. |

## How it works on iOS

- **Data:** databases and `settings.json` in `Library/Application Support/Hiki`, left out of backups (a restored copy
  would sync with another device's id).
- **Sessions:** in the Keychain, this device only.
- **Sign-in:** the system's sign-in sheet (`ASWebAuthenticationSession`) catches `io.hiki:/callback`, the redirect the
  server already accepts for Android.
- **Servers:** `https://` only, as on Android.
- **Safe area:** `platformSafeArea` pads the app's root; the keyboard's height goes to `onScreenKeyboardBottomInset`.
- **Enter and Backspace:** Compose for iOS gives a focused text field's Enter and Backspace to no key handler, from
  neither keyboard: they arrive as edits. `AppKeysTextInput` (`app/src/iosTextInput`, around the whole app) offers them to
  the app's handlers first. App code must import `io.hiki.app.platform.onPreviewKeyEvent`, not Compose's, or its handler
  misses them here. Esc, ⌘+Enter and ⌥+Backspace in a field still don't arrive.
- **External keyboard:** the formatting bar's Hide keyboard button goes while one is connected (`GCKeyboard`).
- **Images:** the system photo picker (no permission needed). HEIC photos arrive as JPEG.

## Building

On Linux, only type-checking works (linking needs Xcode), and only without the spelling engine, since Gradle skips
targets with a C library there:

```bash
./gradlew :app:compileKotlinIosArm64 -Phiki.spelling.directory=/none
```

On a Mac: open `iosApp/iosApp.xcodeproj` (Xcode 16 or later, JDK 21) and run it.

On GitHub: every push to `main` builds the app unsigned. Run by hand with "Start it in simulators", the workflow also
starts it in an iPhone and an iPad simulator; the screenshots and logs are the run's `simulator` artifact.

### Spelling

The engine is a static library linked into the framework, and the languages are files in the app's `spelling` folder,
copied by the build phase "Copy the spelling data". Both come from `<hiki.spelling.directory>/<version>`
([tools/spelling](../tools/spelling/README.md)); Gradle checks their sums. Without that directory, the app builds without
spelling. On GitHub's Macs the workflow downloads it with `tools/spelling/download.py` and sets `hiki.spelling.directory` and
`hiki.spelling.required=true` in `~/.gradle/gradle.properties`.

## TestFlight

Actions → iOS → Run workflow → "Upload to TestFlight". It needs the repository secrets `ASC_KEY_P8` (the key file's
text), `ASC_KEY_ID` and `ASC_ISSUER_ID`: an App Store Connect **team** key with **Admin** access, because Xcode signs with
a certificate Apple manages. `tools/ios/check-app-store-key.py` says whether a key will do.

### Optimization

Linking the framework takes most of a build's time. The workflow offers three levels:

- **light** (default): a release build without devirtualization, escape analysis and the removal of redundant static
  initializer calls. The last one runs out of memory for Hiki, even with 7 GB for Gradle. Dead code elimination has to stay
  on: without it, programs don't run (2.4.21).
  Linking takes about an hour on GitHub's Intel Macs with 5 GB for Gradle; with more, too little is left for clang.
- **none**: Kotlin's debug build; slower and larger, only for testing.
- **full**: Kotlin's normal release build. It doesn't fit on GitHub's Macs (2026-12-22): out of memory with 6 GB for
  Gradle, and with 10 GB there is too little left of the Mac's 14.

The version is `YY.MM.batch` from `SERVER_VERSION`; the build number is the workflow's run number and attempt.

## Not done yet

- Going back by swiping from the screen's edge.
- System notifications for reminders (the snackbar and the Inbox show them, as on Android).
- Text inside SVG images; dropping images onto a page; installed fonts.
- "Update Hiki" says to ask the server's admin; it should point to TestFlight or the App Store.
- To check on a device: Backspace in an empty block and at the start of one, Enter in Remind me's field, both with the
  on-screen and an external keyboard; the formatting bar above the keyboard.
