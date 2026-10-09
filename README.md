# DFU Mac

**Revive or restore an Apple silicon Mac in DFU mode from an Android phone.**
No second Mac, no PC, no Apple Configurator: just your phone and a USB‑C cable.

<p align="center"><img src="docs/screenshot.png" alt="DFU Mac screenshot" width="320"></p>

```
Android phone ──USB‑C to USB‑C cable──▶ Mac (DFU port)
      │
      └─ internet: downloads the macOS IPSW and requests Apple's signature
```

> [!WARNING]
> Restoring firmware is inherently risky. **Restore** erases the Mac's disk, and **Revive**
> keeps data but isn't guaranteed to. Back up what you can first. This project is provided
> as is, without warranty (see [LICENSE](LICENSE)). It is not affiliated with or endorsed by Apple.

## Requirements

- Android 11 or newer, 64‑bit ARM (practically every phone from the last several years)
  with a USB‑C port that supports USB host mode (OTG).
- About **60 GB free** on the phone: a macOS IPSW is ~20–25 GB.
- A USB‑C to USB‑C **data** cable. Charge‑only cables won't work; avoid Thunderbolt cables.
- A Mac with Apple silicon (M1 or later).
- Internet access on the phone, ideally Wi‑Fi.

## Install

1. Download **`DFU-Mac.apk`** from the [latest release](../../releases/latest) on your phone.
2. Open it and allow **Install unknown apps** for your browser or file manager when asked.
3. If Play Protect warns you, choose **Install anyway**. The app isn't on the Play Store.

Or with USB debugging:

```bash
adb install DFU-Mac.apk
```

## Usage

1. Open **DFU Mac** and download the recommended firmware. You can do this before connecting the Mac.
   If you already have an `.ipsw` file, tap **Import an IPSW you already downloaded**.
2. Connect the cable to the Mac's **DFU port**. See Apple's
   [list of DFU ports](https://support.apple.com/en-us/120694); on MacBooks it's usually the
   left USB‑C port nearest the hinge or MagSafe.
3. Put the Mac in DFU mode:
   - **MacBook Air / Pro:** shut it down, then hold **power + left Control + left Option + right Shift**
     for ~10 seconds. Release the three keys but keep holding **power** until the app shows "DFU".
   - **Mac mini / iMac / Mac Studio / Mac Pro:** unplug power for 10 seconds, then hold the
     **power button** while plugging it back in, and keep holding until the app shows "DFU".

   The Mac's screen stays black in DFU mode.
4. When Android asks whether to open **DFU Mac** or allow USB access, tick **Always open** and tap **OK**.
5. Tap **Test without changing anything**. It reads the Mac over USB, checks the firmware and
   requests Apple's signature, without sending anything to the Mac.
6. Pick **Revive** (keeps data) and tap **Start**. If Revive fails, use **Restore (erase everything)**.
7. **Watch the phone for the first few minutes.** The Mac reconnects 2–3 times, and Android may ask
   for USB permission again each time; the phone vibrates when it does. You have 3 minutes to accept.

A restore usually takes 15–40 minutes. Keep the app open and the cable connected.

## Troubleshooting

| Problem | What to try |
|---|---|
| "An Apple device is connected, but not in DFU mode" | Repeat the key combination. The Mac's screen must stay black. |
| Nothing is detected | Use a different (data) cable and check that it's the DFU port. On Samsung phones, turn off **Auto Blocker** (Settings → Security and privacy). If a "USB settings" notification appears, set **USB controlled by** to **This phone**. |
| The restore fails after "Waiting for device…" | Usually a USB permission prompt that wasn't accepted. Try again and accept every prompt. |
| Anything else | Tap **Copy** under the log and [open an issue](../../issues) with it. |

If a restore fails midway, the Mac normally goes back to DFU or recovery mode and you can simply try again.

## How it works

Unlike iOS, Android lets apps talk to arbitrary USB devices through the
[USB Host API](https://developer.android.com/develop/connectivity/usb/host). DFU Mac bundles
[idevicerestore](https://github.com/libimobiledevice/idevicerestore) and the
libimobiledevice stack, cross‑compiled for Android, with a few adaptations:

- **libusb** ([patch](native/patches/libusb-android-inject.patch)): apps can't open
  `/dev/bus/usb` or receive udev events. Instead, every device open is delegated to Java
  (`UsbManager.openDevice`), and attach/detach events are fed in from Java.
- **usbmuxd** runs as a thread inside the app, on a private UNIX socket.
- **idevicerestore** ([patch](native/patches/idevicerestore-android-timeouts.patch)): longer
  reconnect timeouts, so there's time to accept Android's USB permission prompts.

The UI is a single HTML page ([`app/src/main/assets/index.html`](app/src/main/assets/index.html))
in a WebView, backed by [`Core.java`](app/src/main/java/app/dfumac/Core.java). The JNI bridge is
in [`native/engine/dfuengine.c`](native/engine/dfuengine.c).

## Building from source

Requirements: JDK 17+, the Android SDK with **NDK r30** and platform 36, plus
`git autoconf automake libtool pkg-config cmake ninja`. On macOS with Homebrew:

```bash
brew install openjdk@21 autoconf automake libtool pkg-config cmake ninja
brew install --cask android-commandlinetools
sdkmanager "ndk;30.0.16248370" "platforms;android-36" "build-tools;36.0.0"
```

Then:

```bash
export ANDROID_HOME=/path/to/android/sdk
./native/build.sh          # OpenSSL, curl, libzip, libusb, libimobiledevice, usbmuxd, idevicerestore (~15 min)
./gradlew assembleRelease  # → app/build/outputs/apk/release/app-release.apk
```

To sign release builds with your own key, create a `keystore.properties` file (it's in `.gitignore`):

```properties
storeFile=/absolute/path/to/release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

## License

[GPL-3.0](LICENSE). Bundled components and their licenses are listed in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Mac, macOS and Apple silicon are trademarks of Apple Inc.
