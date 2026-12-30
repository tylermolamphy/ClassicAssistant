# Watch app

Records what you say on a Pebble Time 2, Pebble Round 2 or Pebble 2 Duo, and sends it to the Android app, which does
the rest. The Android app contains it and installs it from Settings, using the Pebble app.

To build it, [install the Pebble SDK](https://developer.repebble.com/sdk/) and run `pebble build` here. Gradle then
puts it in the APK. Without that, the APK is built without the watch app and Settings doesn't offer it.

- Raise `version` in `package.json` with every change, or Settings won't offer the update.
- The message keys, `uuid` and audio format are also in `WatchListenerService.kt`, `WatchApp.kt` and `WatchAudio.kt`.
- To try it without a watch: `pebble install --emulator emery`, then `pebble emu-mic --emulator emery --file speech.wav`.
