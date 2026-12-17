# Power cost of keeping screen-off volume keys active

The app implements the static PCM option for at most ten minutes after a pause at zero. It
releases the output on resume, cancellation or expiry, then closes the app's task on expiry while
preserving the selected track and position. Power consumption has not been measured. Hardware
offload remains a possible future optimization, not part of this implementation.

## The important limit

Avoiding Java work is not sufficient. A normal PCM `AudioTrack`, including a static looping
track, can keep AudioFlinger's mixer active and retain its `AudioMix` partial wake lock. The app
does not have to hold its own wake lock for the device to lose opportunities for deep suspend.
Silence and zero system volume do not imply that the active audio path is powered down.

The useful distinction is therefore:

| Candidate | Application work | Remaining potential cost |
| --- | --- | --- |
| A static PCM loop with power-saving output requested | One initial buffer upload; no application refill loop or decoding | Native loop bookkeeping, system mixer, output/HAL and possibly a system wake lock |
| An actually offloaded stream with offload scheduling | Occasional compressed-buffer refills and stream maintenance | Audio DSP/output/HAL and occasional application-processor wakeups |

Offload is the candidate for the lowest system power because it can let the main processor
suspend while audio continues. It is device-, format- and route-dependent. This does not establish
an absolute winner without measuring the device, especially for a silent stream.

## Portable starting point: static PCM

- Use a separate `AudioTrack` with media/music attributes. Keep the actual content player paused
  at its saved position.
- Request `PERFORMANCE_MODE_POWER_SAVING`, then inspect the actual `getPerformanceMode()` result.
  The request is a hint, not proof of DSP offload or of a particular hardware output.
- Use PCM 16-bit and start with the native output sample rate to avoid unnecessary resampling.
  Mono is a reasonable starting configuration; compare stereo if it changes output-path
  selection on a device. A lower sample rate or smaller sample format is not automatically more
  energy efficient if the mixer converts it to the same hardware format anyway.
- Upload a buffer of literal digital zeros once and use `MODE_STATIC`/`setLoopPoints` for
  indefinite looping. A several-second loop is a reasonable starting point. Do not minimize the
  loop to a handful of samples: native loop processing may still wake a client thread at loop
  boundaries, even without an application position listener. Benchmark longer loops rather than
  assuming that larger is always better. At 48 kHz, mono PCM16 costs about 96 kB per second.
- Avoid effects, playback-speed changes, spatial processing and low-latency output requests.
  Keep the output only for the armed waiting state and release it after playback resumes, the
  user cancels or the service is destroyed.

This reduces application work, but does not remove the mixer's hardware/software power floor.
Increasing a static sample's length does not necessarily increase the HAL's actual mixing period.

## Lower-power candidate: hardware offload

- Check offload support for the exact media attributes, route and format. Supported AAC/MP3
  silence is a common candidate; some devices/Android versions have additional offload paths.
- Confirm actual offloaded playback, rather than merely setting a preference. Media3 1.10.1 has
  `AudioOffloadListener.onOffloadedPlayback` and `isSleepingForOffload()` diagnostics.
- Enable the player's audio offload preferences and preserve offload scheduling. In this Media3
  version the player releases its local wake lock while `isSleepingForOffload()` is true.
- Use a sufficiently long local silent asset or continuous encoded stream, buffer efficiently,
  and avoid frequent file-end transitions and audio-output recreation. Any transition must retain
  functional screen-off volume handling; gaps must be checked, not assumed harmless.
- Do not assume that `MODE_STATIC` plus an offload flag creates a DSP loop. The checked Java/JNI
  implementation's static path creates a shared-memory track without an offload request, and
  native `AudioTrack::setLoop` rejects offloaded/direct tracks. This is a different implementation
  from a simple static PCM loop.
- If no offload path works, fall back explicitly to static PCM and measure its power cost.

Neither scheme should repeatedly start and stop audio to save power: gaps restore the original
problem of volume keys being discarded while no music stream is active.

## UI work during waiting

`PlayerScreen.rememberPlayerState` reads the controller position every 500 ms only while the UI
is started/visible and playback is advancing. Player events update the paused position and session
extras update the waiting state, so waiting with the display off needs no UI polling.

## Measuring the achievable limit

Compare full-device discharge in the same conditions for:

1. Normal paused playback with no silent output.
2. Static PCM with power-saving output requested.
3. Verified offloaded silence with the player sleeping between refills, if supported.

Use the same device, OS, route, connectivity and comparable charge/temperature ranges. Run
several-hour trials and repeat them. Measure differences from the baseline; do not infer total
cost from the application's CPU usage or battery attribution alone, since work can move to
audioserver and hardware. Public battery charge-counter readings can help where supported;
unsupported or coarse counters are not evidence of negligible consumption. Device power
instrumentation provides a more precise measurement when available.

Also verify that physical volume up still changes `STREAM_MUSIC` and resumes playback after a
long screen-off wait in every candidate. A low-power output that loses the trigger is unsuitable.

There is no defensible universal minimum in mA or percent/hour from the API contract. As an
**illustrative budget**, not a prediction, for a 5000 mAh battery:

| Additional average battery current | Additional capacity used per 24 hours |
| --- | --- |
| 1 mA | 0.48% |
| 5 mA | 2.4% |
| 20 mA | 9.6% |

A requirement of at most 1% additional capacity per day would correspond to about 2.1 mA on
that nominal battery. Whether a particular phone can meet it must be measured.

## Sources checked

- [GrapheneOS AudioTrack Java implementation](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/media/java/android/media/AudioTrack.java)
- [GrapheneOS AudioTrack JNI implementation](https://github.com/GrapheneOS/platform_frameworks_base/blob/17-qpr2/core/jni/android_media_AudioTrack.cpp)
- [AOSP native AudioTrack](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/media/libaudioclient/AudioTrack.cpp)
- [AOSP AudioFlinger threads](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/services/audioflinger/Threads.cpp)
- Media3 1.10.1 source JAR: `ExoPlayer.isSleepingForOffload`,
  `ExoPlayerImpl.updateWakeAndWifiLock` and `AudioOffloadListener`.
