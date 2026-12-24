---
name: verify
description: Test, install, and drive the GSD Android app on an emulator, and prove a change works with test results and screenshots. Use before every commit that changes app or core code, and whenever you're asked to verify, prove, or smoke-test a change.
---

# verify

The JVM gate proves most behavior in seconds. The emulator proves what the user sees. Do both for a change to `:app`.

## 1. JVM gate

```bash
./gradlew :core:model:test testDebugUnitTest :app:assembleDebug
```

This is what CI runs. If the change stays inside `:core:model` or `:core:sync` and nothing on screen depends on it, stop here and report.

`:core:store` runs its instrumented tests here under Robolectric. Most `:app` instrumented tests don't run here, so a green JVM gate says little about a Compose change.

## 2. Pin an emulator

A physical phone is often attached over wireless ADB. Without a pin, installs and tests can land on the owner's phone.

```bash
adb devices -l
export ANDROID_SERIAL=emulator-5554     # must start with "emulator-"
```

Stop if `ANDROID_SERIAL` doesn't start with `emulator-`. Never install on, clear, or uninstall from a physical device. If no emulator is running, list them with `emulator -list-avds` and start one. The last recorded one is `gsd-release` (Pixel 7, Android 16). If this machine has none, report the rest as DEFERRED.

## 3. Run the matching instrumented test

```bash
./gradlew :app:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=dev.vinny.gsd.editor.TaskEditorTest
```

Tests live in `app/src/androidTest/kotlin/dev/vinny/gsd/`, grouped by feature. For a Room change, run `./gradlew :core:store:connectedDebugAndroidTest`. Check that the test count isn't zero, because a mistyped class name proves nothing.

## 4. Drive the app and look at it

```bash
./gradlew :app:installDebug
adb logcat -c
adb shell am start -n dev.vinny.gsd/.MainActivity
adb exec-out screencap -p > build/verify.png
adb logcat -d AndroidRuntime:E '*:S'
```

- A fresh install opens onboarding. Tap Skip before you judge the Matrix.
- Use `adb shell uiautomator dump` to find an element's bounds instead of guessing at coordinates.
- Open capture directly with `adb shell am start -a android.intent.action.VIEW -d "gsd://capture" dev.vinny.gsd`.
- For a visual change, check dark theme with `adb shell cmd uimode night yes`, then set it back with `no`.
- Force-stop and reopen the app after a write. The change must still be there.

Open the screenshot and read it. A file on disk isn't proof until you've looked at it.

## 5. Release-only risks

The release build shrinks code with R8, and the debug build doesn't. If the change adds a dependency, reflection, serialization, or a ProGuard rule, a debug pass isn't enough. Signing happens on the owner's Mac, so report a minified smoke test as not checked unless you ran one.

## Report

```
Verification: <the change in one line>
JVM gate: PASS / FAIL
Emulator: <name and serial>
Instrumented: <class>, <count> ran
Looked at: <screenshot paths, light and dark>
Not checked: <signed-in sync, minified build, physical device, or others>
Verdict: PASS / FAIL / DEFERRED
```

When the code and `docs/gsd-android-spec.md` disagree, the spec wins. Never make a failing check pass with a retry, a sleep, or a skip.
