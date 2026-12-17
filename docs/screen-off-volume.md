# Resuming with the display off

The app now uses the static silent-output workaround below for a bounded ten-minute resume
window. Expiry releases the output and service, removes the notification and closes the player's
task while keeping the selected track and position. The investigation below describes the
original failure without that output; hardware verification of the workaround is still needed.

## Report and likely cause

On a Samsung Galaxy running Android 13, volume zero pauses playback. Volume up resumes in the
background and on the illuminated lock screen, but fails with the display off. Waking the display
without unlocking makes volume up work again.
The reporter also confirmed that media volume itself remains at zero when volume up is pressed
with the display off, rather than changing without triggering playback.

Android 13 AOSP contains a matching restriction:

1. With the display off, `PhoneWindowManager` forwards volume keys with `musicOnly = true`.
2. `MediaSessionStack.getDefaultVolumeSession()` chooses a session with active playback. Our
   paused session is not eligible just because its service has a foreground notification.
3. If there is no eligible session and no active music stream, `MediaSessionService` returns
   without adjusting volume. Its diagnostic message is
   `Nothing is playing on the music stream. Skipping volume event`.

Consequently, a volume observer may have nothing to observe: the key did not change media volume.
The distinction is the display's interactive state, not whether the keyguard is locked.
This is a strong explanation of the report, but the Samsung firmware itself has not been traced.

Sources:

- [Android 13 PhoneWindowManager](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android13-release/services/core/java/com/android/server/policy/PhoneWindowManager.java)
- [Android 13 MediaSessionStack](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android13-release/services/core/java/com/android/server/media/MediaSessionStack.java)
- [Android 13 MediaSessionService](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android13-release/services/core/java/com/android/server/media/MediaSessionService.java)

## Other explanations considered

| Possibility | Assessment |
| --- | --- |
| Device volume observation disabled | Fixed by enabling `setDeviceVolumeControlEnabled(true)`; explains the earlier failure even with the display on. |
| Screen-off volume key discarded by system policy | Matches both AOSP code and the reported difference between an illuminated lock screen and a dark display. |
| CPU sleep or delayed broadcast | Can delay an observer. A foreground service does not keep the CPU awake; our short wake lock is acquired only after receiving the callback. This is separate from the system discarding a key. |
| Samsung battery restrictions or service termination | Still possible, especially after a long wait. Check whether the service and session remain present. The display-on test makes this less likely for the immediate failure. |
| Volume keys controlling another stream | Compare the actual media volume before and after the key press. The app deliberately observes `STREAM_MUSIC`, not ringer volume. |
| Media3's paused foreground timeout | Relevant to failures after ten minutes; does not explain an immediate display-off/display-on difference. The service explicitly keeps its foreground notification while waiting. |

## New Android versions and alternatives

The public API 37 SDK has no general background volume-key listener for ordinary apps. The same
`musicOnly`/inactive-stream check is present in current AOSP main. Some volume APIs found in
framework sources are hidden or system APIs and require privileged permissions. Updating Android
does not provide a portable solution to this behavior.

- A separate silent `AudioTrack` can keep `STREAM_MUSIC` active while ExoPlayer and the content
  position remain paused. A static looping buffer needs no Java polling or app-held permanent
  wake lock, but still keeps an audio output active and consumes additional energy. The cost
  needs measurement on the target device. This workaround is now used for at most ten minutes
  per pause at zero; it ends immediately on resume or cancellation.
  See [silent audio power investigation](silent-audio-power.md) for static PCM, hardware offload,
  system wake locks and a measurement plan.
- A regular partial wake lock or volume polling cannot make Android process a discarded key.
- Accessibility key filtering requires explicit user setup and is not a portable screen-off
  solution either: Android 13's `AccessibilityInputFilter` skips its accessibility event chain
  when `FLAG_PASS_TO_USER` is absent, as can happen with screen-off volume keys.
- The system volume long-press listener is a separate possible route without a continuous audio
  output. It requires a hidden API and an ADB-granted development permission; see below.
- The notification/lock-screen Play action and a headset's media Play button are supported ways
  to resume without maintaining an audio output during the pause. They are different events from
  volume up. The display can also be woken before pressing volume up.

Additional sources:

- [Current AOSP MediaSessionService](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/media/MediaSessionService.java)
- [Android 13 AccessibilityInputFilter](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android13-release/services/accessibility/java/com/android/server/accessibility/AccessibilityInputFilter.java)

## Accessibility versus privileged key handling

An accessibility service can request `canRequestFilterKeyEvents` and
`FLAG_REQUEST_FILTER_KEY_EVENTS` and implement `onKeyEvent`. This lets it filter keys before
ordinary applications, but does not put it ahead of the window policy's screen-off processing.
In Android 13, `PhoneWindowManager` can omit `ACTION_PASS_TO_USER` for physical keys while the
display is off. `AccessibilityInputFilter` checks the resulting `FLAG_PASS_TO_USER` and skips
accessibility processing if the flag is absent. Vendor policies can differ, so accessibility
alone is a device-specific experiment, not a general solution.

There is a more targeted option for **holding** volume up:

- Android's hidden `MediaSessionManager.setOnVolumeKeyLongPressListener` receives long presses
  before the normal volume dispatch reaches the inactive-music check. A short tap follows the
  normal path and is not delivered as a long press.
- Its `SET_VOLUME_KEY_LONG_PRESS_LISTENER` permission has protection level
  `signature|privileged|development` in Android 13 and current AOSP. The `development` flag means
  it can be granted through ADB after the app declares it; root is not intrinsically required.
- Hidden API access restrictions also need handling; the permission alone is not a public SDK
  integration. Samsung compatibility remains untested.
- Only one listener is allowed per full user, and an existing owner can prevent registration.
  The player should register only while waiting at volume zero and unregister after resuming,
  cancellation or service destruction.
- A handler could raise media volume to an audible value and resume the saved position. It needs
  neither a continuous audio output nor periodic volume polling. This option is not implemented.

Privileged input bridges using ADB/Shizuku/root can offer other approaches. For example,
[Key Mapper's system bridge](https://github.com/keymapperorg/KeyMapper/blob/develop/sysbridge/src/main/java/io/github/sds100/keymapper/sysbridge/service/SystemBridge.kt)
runs as shell/root and reads low-level evdev events separately from accessibility. Whether an
ADB/Shizuku bridge can access those devices depends on SELinux and vendor restrictions; rootless
access must not be assumed for every firmware. This is a separate setup from simply enabling an
accessibility service.

Relevant platform definitions:

- [Android 13 MediaSessionManager](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android13-release/media/java/android/media/session/MediaSessionManager.java)
- [Android 13 permission protection levels](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android13-release/core/res/AndroidManifest.xml)

## GrapheneOS and a discreet physical trigger

The requested use case is a button press in a pocket, with no display wake, for playback or a
panic action. ADB-granted hidden APIs are not an acceptable deployment requirement for this
use case. A continuously active audio output is also undesirable.

Checked GrapheneOS's `17-qpr2` framework sources on 2026-12-17:

- [`MediaSessionService`](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/services/core/java/com/android/server/media/MediaSessionService.java)
  retains both the inactive-music check for screen-off volume handling and the privileged
  permission check for registering a long-press listener.
- [`AccessibilityInputFilter`](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/services/accessibility/java/com/android/server/accessibility/AccessibilityInputFilter.java)
  still bypasses accessibility key processing when `FLAG_PASS_TO_USER` is absent.
- GrapheneOS's [accessibility guidance](https://grapheneos.org/usage#accessibility) explicitly
  recommends avoiding third-party accessibility services where possible because of their broad
  capabilities. Enabling one is not automatically a preferable security tradeoff to a targeted
  development permission.

No supported public API was found that lets an ordinary app claim a built-in volume button for
this use case under all of these constraints. A system-provided, user-configurable hardware
shortcut could support it without granting the app general input access, but that requires OS
support rather than an application-only change.

The configurable accessibility shortcut that **holds both volume keys** is different from the
hidden listener for holding a single volume key. GrapheneOS Settings includes this shortcut and
an option to allow it from the lock screen. However, in the checked `17-qpr2` sources,
[`KeyGestureController.interceptKeyBeforeQueueing`](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/services/core/java/com/android/server/input/KeyGestureController.java)
passes `interactive && isDefaultDisplayOn` into the combination recognizer.
[`KeyCombinationManager`](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/services/core/java/com/android/server/input/KeyCombinationManager.java)
starts combinations only when the default display is interactive. The Settings option for a
locked screen therefore does not establish support for initiating the shortcut with the display
off. Holding one volume key is not a generally assignable application shortcut in these Settings.

An external physical trigger offers supported alternatives without silently keeping audio active:

- For playback, a headset or media remote must send **Play/Pause**, not just Volume Up. Android
  routes media buttons to a media session separately from volume adjustment. It can resume with
  the display off, subject to normal session selection and playback-resumption handling.
  In this particular app, Play while media volume is zero currently pauses again. Supporting the
  alternative would require explicitly handling the selected media-button action while waiting:
  raise media volume to an audible value, then resume the saved position. It is not working as a
  substitute for volume up in the current implementation.
- For a dedicated panic action, a paired BLE button with an app-specific connection and companion
  device background support avoids relying on the currently selected media session. Association
  alone is not delivery of button events: the app must implement the device protocol, connection
  lifecycle and the appropriate background execution model.

These are architectural alternatives, not hardware tested with this app or GrapheneOS. A generic
Bluetooth camera shutter that sends volume keys does not automatically solve the problem.

Android documentation:

- [Media3 media button handling](https://developer.android.com/media/media3/session/control-playback#customize-media-button-handling)
- [Bluetooth LE background communication](https://developer.android.com/develop/connectivity/bluetooth/ble/background)

## Distinguishing the causes on a phone

While waiting at volume zero with the display off, capture:

```sh
adb shell dumpsys power
adb shell dumpsys audio
adb shell dumpsys media_session
adb shell dumpsys activity services ai.operatorium.volumeplayer
```

Press physical volume up and capture audio state again. If media volume stays zero, the observer
cannot resume playback. As a separate diagnostic, directly change the media stream:

```sh
adb shell cmd media_session volume --stream 3 --set 1
```

If the direct change resumes playback while the physical key does not, the issue is the key's
system handling rather than the player's resume callback. If volume changes but playback stays
paused, investigate service lifetime, volume event delivery and CPU sleep. Do not rely solely on
`adb shell input keyevent` to reproduce physical buttons: injected input may follow different
policy paths.
