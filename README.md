# Assistant Launcher

A small Android app that lists the assistant apps installed on the phone and opens any of them
on demand, without changing your default assistant.

- Lists every installed assistant: the known catalog (package plus the activity that opens its
  voice or assist screen), plus any other installed app that handles `android.intent.action.ASSIST`
  or ships a `VoiceInteractionService`.
- Tap to launch. A normal `startActivity` is tried first. Through [Shizuku](https://shizuku.rikka.app/),
  `am start` runs as the shell user for screens that ordinary apps can't open, such as the Gemini
  overlay or ChatGPT's voice assistant.
- Marks the current default assistant. It reads `settings get secure assistant` through Shizuku
  and never changes the default.
- Long-press an assistant to pin it to the home screen or to see its launch routes.

Requires Android 11+ (minSdk 30). Shizuku is optional; without it, only direct launches work.

## Build

- `.github/workflows/build.yml` builds the signed release APK only (artifact `assistlaunch-apk`).
- `.github/workflows/test.yml` runs unit tests and lint separately, so it never blocks the build.
- Release signing reads from the environment (`AL_KEYSTORE_PATH`, `AL_KEYSTORE_PASSWORD`,
  `AL_KEY_ALIAS`, `AL_KEY_PASSWORD`). In CI these come from repository secrets. No keys are in this repo.

## Credits and license

The assistant catalog (package and activity names) and the Shizuku UserService launch approach
come from **[SwitchAI](https://github.com/WSTxda/SwitchAI)** by WSTxda, licensed GPL-3.0.
Thank you!

This project is therefore also licensed under the **GNU General Public License v3.0**; see [LICENSE](LICENSE).
