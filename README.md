# Resume Player

A minimal native Android audio player. It plays local audio files with the screen locked and
pauses when the system media volume reaches zero. Raising the volume above zero within ten minutes
resumes from the same position. After ten minutes without resuming, the notification disappears
and the player closes, keeping the track and position for its next launch.

The application ID is `ai.operatorium.volumeplayer` and stays stable across releases.

## Requirements

- JDK 17 or newer (the bundled Gradle 9.3.1 wrapper also runs on JDK 25).
- Android SDK platform 37 and build tools installed; set `ANDROID_HOME` or create
  `local.properties` with `sdk.dir=/path/to/android-sdk`.
- An Android device or emulator with API 26 or newer. Notifications must be allowed for the app.

## Build and install

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`local.properties` and build outputs are ignored by Git.

## Use

1. Tap **Open audio** and select one or more local audio files.
2. Tap play.
3. Turn the media volume down to zero: playback pauses and the notification says
   **Volume up to continue**.
4. Press volume up within ten minutes, including with the display off: playback resumes from the
   saved position. Each new pause at zero starts a new ten-minute window; pressing volume down
   again at zero does not extend it.
5. After ten minutes without resuming, the player stops its silent output and service, removes the
   notification, and closes its activity/task. Unlocking reveals whatever was underneath. The
   selected track and position remain saved; open the app and tap play to continue later.
6. Swipe away the notification or tap **Stop**: the pending resume is cancelled and pressing
   volume up does nothing.

An explicit pause from the app or notification also cancels the pending resume.

## Design

- `PlaybackService` is a `MediaSessionService` with a `mediaPlayback` foreground service and an
  ExoPlayer. The UI is a `MediaController`, so playback survives activity recreation and a locked
  screen.
- System volume is observed with `Player.Listener.onDeviceVolumeChanged(volume, muted)`. This is
  the Media3 device-volume stream (`STREAM_MUSIC`), not the player's local float volume.
  `setDeviceVolumeControlEnabled(true)` enables this observation; without it ExoPlayer does not
  report system volume changes.
- Reaching zero saves the playlist index and `player.currentPosition` and pauses the content.
  A separate static PCM `AudioTrack` loops digital zeros with power-saving output requested,
  keeping music volume keys active while the display is off. Its buffer uses the native output
  sample rate, PCM16 mono and a five-second loop. It needs no application refill loop or decoder.
- The ten-minute deadline uses elapsed real time and is persisted with the boot count, so service
  recreation cannot grant a new window and a reboot cannot rearm stale waiting state. A handler
  and a listener-based wakeup alarm schedule cleanup; volume callbacks and activity return also
  check expiry. Android can defer alarm delivery in power-saving modes; an expired wait cannot
  resume playback even if a callback arrives late.
- Resuming or cancelling releases the silent output and cancels the timeout. Expiry additionally
  releases the media session/player, removes the notification and finishes the app's task without
  launching another app. Playback position and playlist index survive cleanup.
- No permanent app-held wake lock is added; a short wake lock is used when resuming. The system
  mixer/audio hardware can still consume power or hold an `AudioMix` wake lock while silence is
  active. This workaround is not DSP offload. UI position polling stops while paused or invisible.
- Selected files are copied into app-private storage, so playback does not depend on the source
  document URI staying valid.
- The notification has a non-ongoing style, a **Stop** action, and a delete intent. Swiping it away
  clears the pending resume state.

A browser/PWA cannot implement this behaviour: web APIs cannot read the Android system media
volume or receive reliable hardware volume-button events while the screen is locked.

## Release APK and Obtainium

Releases are built by `.github/workflows/release.yml` on GitHub Actions.

1. Run this once to create the signing key and print the secret value. The key and certificate live
   only in shell variables; the PKCS#12 keystore is written straight to stdout, so no file is
   created locally. The alias and both passwords must match the values fixed in the workflow
   (`resume-player`):

   ```sh
   KEY=$(openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null) &&
   CERT=$(openssl req -new -x509 -key <(printf '%s\n' "$KEY") \
     -days 3650 -subj '/CN=Resume Player' 2>/dev/null) &&
   openssl pkcs12 -export -inkey <(printf '%s\n' "$KEY") \
     -in <(printf '%s\n' "$CERT") -name resume-player \
     -passout pass:resume-player 2>/dev/null | base64 | tr -d '\n'
   ```

2. Add one repository secret:

   - `KEYSTORE_BASE64` — the text printed by the command above.

   `openssl` builds the PKCS#12 keystore in memory; `base64` turns it into one line of text for the
   secret. The workflow decodes it into `resume-player.p12` and signs with `storeType = pkcs12`.
   The keystore lives only in `KEYSTORE_BASE64`: every release is signed by GitHub Actions from
   that secret, and no local copy is needed. Running the command again produces a different
   keystore, but that changes nothing until you replace the secret. Replacing `KEYSTORE_BASE64`
   changes the signature, so Obtainium will refuse to update already installed users; they would
   have to reinstall. The alias and passwords are deliberately simple and live in the workflow:
   without the keystore in the secret they cannot sign anything.

3. Push a tag such as `v1.0.0`. The workflow builds a signed APK, names it
   `resume-player-<version>.apk`, and attaches it to a GitHub Release. `versionName` comes from the
   tag without `v`; `versionCode` uses the workflow run number so Obtainium sees a monotonically
   increasing version.

4. In Obtainium, add a GitHub app with repository `mburyakov/resume-player`. Obtainium reads the
   latest GitHub Release and installs the `.apk` asset. Updates keep the same signature for as long
   as `KEYSTORE_BASE64` is not changed.

A manual release can also be started with **Run workflow** and an explicit version name.

## Verification

With a device connected:

```sh
adb shell dumpsys power | grep -i 'wake.*lock'      # check app and system AudioMix wake locks
adb shell dumpsys audio                              # media stream volume/mute state
adb shell cmd audio set-enable-hardening enable      # Android 17 background-audio hardening
adb shell dumpsys deviceidle force-idle              # simulate Doze while waiting
adb shell dumpsys deviceidle unforce
```

Manual checks:

- Lock the screen while playing, reduce volume to zero, then raise it before ten minutes and
  confirm the same position resumes without waking the display.
- Pause at zero again, wait more than ten minutes, and confirm the notification disappears,
  volume up does nothing, and unlocking shows the screen underneath the closed player.
- Reopen the app and tap play at audible volume; confirm the same track and position are restored,
  including a track other than the first in a playlist.
- Repeat volume-down presses at zero and confirm they do not extend the deadline. Resume and
  pause again and confirm that the previous timeout cannot close the new waiting window.
- Dismiss the notification or tap Stop and confirm there is no silent output or pending timeout.
- Check the timeout while the app is visible, in the background, and after service recreation.

See [screen-off volume investigation](docs/screen-off-volume.md) for the AOSP policy behind the
silent-output workaround, and [power considerations](docs/silent-audio-power.md) for its cost.
