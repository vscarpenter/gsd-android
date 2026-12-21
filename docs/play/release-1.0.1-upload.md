# 1.0.1 upload: instructions for Claude on the Mac

Written 2026-12-20 on the Linux machine, which has no upload key. It built an unsigned bundle to prove the
release configuration, and Play won't accept that one. The signed build and the upload run on the Mac.

Run these steps in order. Stop where a step says to ask the owner.

## What is already true

- `main` at `255e051` holds 1.0.1 (versionCode 19). It carries the fixes from #125, #126, #127, #128, and #129.
- Android CI and CodeQL are green on `255e051`.
- `core/model/src/main/resources/whats-new.json` matches gsd-task-manager `main` byte for byte
  (md5 `a7795307`). The web release PR (#831, v15.4.0) is merged.
- The Play release notes are in `docs/play/listing.md` under "1.0.1 release notes (en-US)", at 405 of 500
  characters.
- On Linux, `./gradlew testDebugUnitTest :app:lintRelease :app:bundleRelease` passed on `255e051`. The JVM gate
  ran 908 tests with 0 failures: `:core:model` 275, `:core:sync` 282, `:core:store` 108, and `:app` 243.
  Release lint has 0 errors and 40 warnings. The merged manifest reads versionCode 19 and versionName 1.0.1.
- Play holds 18 (1.0.0) on both Production and Alpha. Nobody opened the Console on 2026-12-20, so confirm that
  in step 6.

## What nobody has checked yet

- No signed 1.0.1 bundle exists.
- The connected suite hasn't run on this commit. Linux has no emulator.
- Nobody has installed 1.0.1 on an emulator or a device.

## Two questions for the owner, before the Console

Ask both before step 6. The owner hasn't answered either.

1. Which track? 1.0.0 went to Alpha first, and the owner promoted it to Production after a Pixel check. My
   recommendation is the same path for 1.0.1. Straight to Production is the other option, since every change
   is a fix.
2. May the session send the release for review? Managed publishing is off, so Google's approval publishes the
   release with no second step.

## Steps

1. Sync and check the tree. Run `git switch main && git pull`. Confirm `app/build.gradle.kts` reads
   versionCode 19 and versionName 1.0.1, and that `keystore.properties` sits in the repo root. If `main` has
   moved past `255e051`, read what landed and tell the owner before building.

2. Run the gates. `./gradlew :core:model:test testDebugUnitTest` should match the counts above. Force the
   tests to rerun, as the earlier releases did, so a cached result doesn't stand in for a run. Then run
   `./gradlew connectedAndroidTest` on the `gsd-release` emulator (Pixel 7, Android 16). The 1.0.0 run had
   `:core:store` 93 and `:app` 341. The counts may differ now, so record what this run reports. Stop on any
   failure.

3. Build the signed bundle and APK with `./gradlew :app:lintRelease :app:bundleRelease :app:assembleRelease`.
   Copy the bundle to `build/play-release/1.0.1/gsd-1.0.1-versionCode19.aab`, as the earlier releases did.
   Record its size and SHA-256.

4. Verify the artifact the way the 1.0.0 record in `tasks/todo.md` describes. The local
   `docs/play/submission-checklist.md` has the exact commands. Check each of these:
   - Bundletool validates the bundle, and it reads versionCode 19 and versionName 1.0.1.
   - The signing certificate matches the recorded upload certificate (`7d88b21d`). Stop if it doesn't.
   - Native libraries have 16 KB load segments.
   - The release dex holds `https://api.vinny.io` and no `10.0.2.2`.
   - The APK carries `whats-new.json` with md5 `a7795307`.

5. Smoke the signed APKs as an upgrade on a clean emulator. Install 1.0.0 from `build/play-release/1.0.0/`,
   skip onboarding, and capture two tasks. Install 1.0.1 over it. Then check:
   - Both tasks survive, and onboarding doesn't show again.
   - No post-update cue appears. The 1.0.1 entry has `notable` set to false.
   - About reads "Version 1.0.1 (build 19)".
   - What's new lists 1.0.1 (December 20, 2026) above 1.0.0, with its eight fixes.
   - In the editor, type a tag without adding it, then press Save. The task keeps the tag (#125).
   - Type a subtask without adding it, then close the editor. It asks before it discards the subtask.
   - Logcat and the crash buffer hold no fatal exception.

6. Ask the owner the two questions above. Then open the Play Console through Chrome and read the tracks before
   changing anything. Production and Alpha should each hold 18 (1.0.0).

7. Create the release on the track the owner chose. For Alpha, the path is Test and release, Closed testing,
   Alpha, Create new release. Upload the `.aab` from step 3. The Console should read it as 19 (1.0.1), API 31+,
   target SDK 36, and move 18 to Not included. Keep the suggested release name, `19 (1.0.1)`. Replace the
   notes template with the 1.0.1 text from `docs/play/listing.md`, inside the `<en-US>` tags.

8. Read the review step. Expect one warning, the native debug symbols advisory. The 1.0.0 upload had device
   coverage of 5,795 phones and 4,166 tablets, with 0 lost. Tell the owner about any other warning, any
   error, or any lost device before going on.

9. Save. Send the change for review only after the owner says yes in this session. Record the send time and
   the status the Console shows.

10. Record the run. Add a "Resuming From Here" block at the top of `tasks/todo.md` with the gate counts, the
    artifact's size and SHA-256, the smoke result, the Console walk, and both times. Use Central time, since
    the Console shows Pacific. When 1.0.1 publishes, update the Play line in `CLAUDE.md`, which still names
    1.0.0 and versionCode 18. If the release went to Alpha first, the Production promotion is its own step and
    needs its own yes from the owner. This file is a one-off, so delete it in that PR unless the owner wants it
    kept. `tasks/todo.md` will hold the record.

## If something goes wrong

- If the Console rejects the bundle for its version code, a 19 already exists there. Stop and tell the owner.
  Don't bump the version to get past it.
- If Chrome's extension won't attach to the session, try `/chrome`. The 2026-12-08 block in `tasks/todo.md`
  has the story.
- The Chrome login isn't the owner account, so the pre-launch report doesn't load there. The owner reads it
  from their own login.
