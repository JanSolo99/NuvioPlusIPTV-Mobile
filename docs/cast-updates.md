# Updating the personal Cast build

The Android app can install a new build after the fork publishes it. Bringing upstream changes into that build takes a separate Git merge. The IPTV parent is `homelessbrian/NuvioPlusIPTV-Mobile`. Its own Nuvio merge workflow targets a different project.

## Review an upstream release

From a clean checkout of `ccr-9811ae14-piz5cz` with Git 2.38+ and authenticated GitHub CLI, run

```sh
git pull --ff-only
scripts/cast-upstream
```

The check finds the most recently published IPTV version among the last 100 releases, including betas. You can also pass a specific tag. It fetches the commit and previews conflicts without changing your working files. Open the printed release notes and review changes, especially to the player, native libraries, signing, build scripts and workflows.

To integrate a release, run the printed `--merge` command. It checks the tag still points to the reviewed commit and stops before committing. Resolve conflicts manually and stage each resolution. Keep the Cast receiver and JNI rules alongside upstream rules. Use `git merge --abort` to cancel before committing.

```sh
git diff --cached --stat
./gradlew -Pnuvio.android.distribution=full -Pnuvio.ios.distribution=appstore \
  :composeApp:testAndroidHostTest --tests 'com.nuvio.app.features.cast.*' \
  --tests 'com.nuvio.app.features.updater.*'
git commit
git push origin HEAD:ccr-9811ae14-piz5cz
```

Run broader tests when the player or dependencies change. Check the Cast test APK workflow in Actions for a successful minified release. Confirm H.264 direct playback, Main10, high bitrate, HDR, audio changes while paused, caption selection, seeking, live IPTV and DLNA with real receivers. Previous hardware observations are in [the E16V notes](cast-e16v.md).

## Install on the Moto

For the first update from an older build, open [fork releases](https://github.com/JanSolo99/NuvioPlusIPTV-Mobile/releases) and install the latest `cast-test-…` arm64 APK over **Nuvio + IPTV Test**. Subsequent Cast versions can use the app's update check. Both channel choices use the same fork feed for these builds. Android prompts before installation. If installation fails, keep the installed app and check the build number and signing certificate.

The workflow verifies the APK certificate against the permanent public fingerprint before publishing. Keep the matching keystore, password and GitHub `CAST_TEST_*` secrets backed up privately. Preserve the application ID `com.nuvio.livetv.mobile.test`, increasing minute-based version code, release title, tag and ABI filenames. The updater requires a matching fork download path and GitHub SHA-256 digest.
