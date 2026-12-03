# BabyAware

Hear the nursery in your earbuds while your music keeps playing.

Leave the phone near the baby, keep your earbuds in, and carry on with music,
a podcast or chores. While the room is quiet the app plays nothing. When the
room gets louder than its normal background for more than half a second, the
app turns your other audio down, plays a chime, and lets you hear the room
live until it has been quiet again for ten seconds.

It needs one phone, no account and no internet connection for monitoring. The
sound is never recorded and never leaves the phone.

## From BudSplitter to BabyAware

This repository started as **BudSplitter**: music in one ear and the phone's
microphone in the other, so you can hear a friend talking without stopping
your music.

- **v1.0 (Sept 2026), BudSplitter:** live pass-through of the phone's
  microphone into the earbuds, with notification controls. Tagged `v1.0`.
- **Split-ear experiments (Sept–Nov 2026):** keeping YouTube Music in the left
  ear only and the room in the right ear. Android does not let one app move
  another app's sound to one ear; the only workaround is to record that app's
  audio and replay it, which needs a screen-recording permission every session
  and fails with apps that block recording. While testing I also added a baby
  monitor idea: hear the baby in your earbuds when it cries.
- **v2.0 (Dec 2026), BabyAware:** rebuilt around the baby monitor, the part a
  phone can do better than earbuds' own transparency mode. Split-ear mode was
  dropped for the reasons above.

## Two modes

Pick one on the main screen before pressing Start.

- **This phone stays with your baby.** The phone listens next to the crib; you
  wear the earbuds and hear the room in them while your music keeps playing.
- **The earbuds stay with your baby.** Take the earbuds out of the case and
  leave them near the crib. Their microphone listens; the phone stays with you
  and you use it as usual. When there is a sound, the phone vibrates, shows a
  pop-up alert and plays the room on its speaker. "Listen to the room now" (in
  the app or on the notification) lets you check in at any time. If the
  earbuds go out of range or run out of battery, the phone beeps and warns you
  every minute.

  In this mode Android treats the earbuds like a headset in a phone call, so:
  sound from other apps on the phone may play in the nursery earbuds (keep the
  phone on silent or use other headphones), a phone call may also go to the
  nursery earbuds (switch it to the speaker), and the earbuds last about as
  long as their "talk time", usually a few hours.

## Run it

1. Open this folder in Android Studio (File > Open). If it offers to install
   "Android SDK Platform 36" or an NDK / CMake version, accept.
2. Plug in a real phone. The emulator cannot do Bluetooth earbuds.
3. Press Run.

## Try it without a baby

1. Connect earbuds to the phone and start some music.
2. Open BabyAware, press **Start monitoring** and allow the microphone.
3. Wait for the single chime (10 seconds). The status says "Listening".
4. Talk or clap continuously near the phone for a second.
   You should hear two rising notes, the music gets quieter, and you hear the
   room. Ten quiet seconds later the music comes back.
5. **Play the alert sound** and **Listen to the room now** let you check the
   chime and the live sound at any time while monitoring.
6. Tick "Debug build: pretend Premium is unlocked" to remove the 30-minute
   limit while testing. That checkbox does not exist in the Play Store build.

If alerts come too easily or not at all, move the Sensitivity slider.

## Where things are

| File | What it does |
| --- | --- |
| `app/src/main/cpp/monitor_core.h` | The audio logic: sound detector, chimes, mixing. Plain C++, no Android. |
| `app/src/main/cpp/native-lib.cpp` | Connects that logic to the microphone and earbuds (Oboe library). |
| `app/src/main/cpp/tests/monitor_core_test.cpp` | A test for the audio logic that runs on a computer. |
| `.../babyaware/AudioEngine.kt` | Kotlin's door into the C++ code. |
| `.../babyaware/MonitorService.kt` | Keeps monitoring with the screen off; countdown, alerts, lowering music, 30-minute limit. |
| `.../babyaware/MainActivity.kt` | The screen. |
| `.../babyaware/Billing.kt` | The one-time Premium purchase (Google Play Billing). |
| `.../babyaware/Prefs.kt`, `MonitorState.kt` | Saved settings; what the monitor is doing right now. |

## Selling it (Premium)

The free version stops each session after 30 minutes. Premium is a single
purchase that removes the limit. To switch it on:

1. Create a Google Play developer account and an app with the package name
   `io.github.iamhassanrazach.babyaware` (see `app/build.gradle.kts`; change it
   there **before** the first upload if you want a different one, it is
   permanent afterwards).
2. Upload a release build to the **internal testing** track.
3. In Play Console, in the monetisation section, create a **one-time product**
   (older screens call it an "in-app product") with the ID `premium_unlock`.
   It must match `PRODUCT_ID` in `Billing.kt`. Set a price and activate it.
4. Add your own Google account as a licence tester, install the app from the
   testing link, and buy Premium (testers are not charged).

Purchases do nothing in a build run straight from Android Studio; the button
says so.

## What was checked, and what was not

Checked on a computer before this was handed over:

- the audio logic, with a test that feeds it fake nursery sound
  (quiet room, crying, a bang, a white-noise machine) under a memory-error detector;
- `native-lib.cpp` against the real Oboe 1.9.3 headers;
- every Kotlin file against the Android 36 API;
- every layout, string, drawable and the manifest with Android's resource compiler.

Not checked, because it needs Android Studio, a phone or a Play account:

- the Gradle build itself (first sync);
- `Billing.kt` against the real billing library (it was written from Google's
  current documentation and checked against a hand-made copy of that API);
- anything on a real phone: how it sounds, Bluetooth behaviour, battery use.

To run the audio test yourself (Linux, macOS or WSL):

    cd app/src/main/cpp/tests
    g++ -std=c++17 -fsanitize=address,undefined -I.. monitor_core_test.cpp -o core_test && ./core_test

## Limits to be honest about

- It works only while the earbuds stay connected to the phone, so roughly
  within one flat. Out of range you hear nothing.
- The phone stays in the nursery, so you do not have it with you.
- During a phone call Android gives the microphone to the call and monitoring pauses.
- It reacts to any sustained sound, not specifically to crying.
- It is a convenience, not a safety device.
