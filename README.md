# ASHA Test

An experimental Android app that tries to stream audio to ASHA hearing aids
(e.g. Philips HearLink 3030) from a phone whose system does not enable ASHA,
by implementing the protocol in app space:

1. GATT: find the ASHA service (0xFDF0), read ReadOnlyProperties and the audio PSM,
   subscribe to AudioStatus.
2. Open an LE L2CAP connection-oriented channel to that PSM.
3. Write `Start` to AudioControlPoint (G.722 16 kHz, media).
4. Every 20 ms send one SDU: `[sequence byte][160 bytes G.722]`.

Spec: https://source.android.com/docs/core/connect/bluetooth/asha

Version 0.1 only plays a quiet 500 Hz test tone to ONE hearing aid. Volume is
capped at -48 in code (`AshaClient.MAX_VOLUME`) and starts at -100.

## Build (no Android Studio needed)

1. Create an empty repository on GitHub and push this folder to it.
2. Open the repo's **Actions** tab. The "Build APK" workflow runs on every push.
3. When it finishes (about 3–5 min), open the run and download **AshaTest-apk**
   at the bottom. Unzip it to get `app-debug.apk`.
4. Copy it to the phone and install it (allow "Install unknown apps" when asked).

Or open the folder in Android Studio and run it.

## Test procedure

1. Make sure the hearing aids are paired and connected via the Philips HearLink 2 app.
2. Take the hearing aids out of your ears. Hold one close to your ear to listen.
3. In ASHA Test: **List paired devices**, then tap one hearing aid.
4. **Probe**. The log should show the ASHA version, side, codecs and PSM.
5. **Play 5 s test tone**. Listen for a soft beep.
6. Tap **Copy log** and share it if anything fails.

## Known risks / unknowns

- Android apps cannot choose the exact 20 ms BLE connection interval that ASHA
  expects; the app requests "high priority" (about 11–15 ms) instead. The hearing
  aid may refuse or the audio may stutter.
- The phone's Bluetooth chip/firmware may not support LE L2CAP channels well.
- Streaming audio from other apps (YouTube etc.) is not implemented yet. It
  needs Android's playback-capture API, which some apps block.
