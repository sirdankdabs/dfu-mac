# Third-party software

DFU Mac bundles the following open-source components, compiled for Android by
[`native/build.sh`](native/build.sh) from the exact upstream revisions listed there.
Because usbmuxd is licensed under the GPL-3.0, the app as a whole is distributed under the
[GNU General Public License v3.0](LICENSE).

| Component | License | Source | Modified |
|---|---|---|---|
| [idevicerestore](https://github.com/libimobiledevice/idevicerestore) | LGPL-3.0 | `4b3e847` | Yes: longer reconnect timeouts ([patch](native/patches/idevicerestore-android-timeouts.patch)) |
| [usbmuxd](https://github.com/libimobiledevice/usbmuxd) | GPL-3.0 | `3ded00c` | Yes: runs as a thread; signal handling disabled (see `native/build.sh`) |
| [libusb](https://github.com/libusb/libusb) | LGPL-2.1-or-later | `abba63e` | Yes: Android device injection ([patch](native/patches/libusb-android-inject.patch)) |
| [libirecovery](https://github.com/libimobiledevice/libirecovery) | LGPL-2.1-or-later | `93c117c` | No |
| [libimobiledevice](https://github.com/libimobiledevice/libimobiledevice) | LGPL-2.1-or-later | `fa0f791` | No |
| [libimobiledevice-glue](https://github.com/libimobiledevice/libimobiledevice-glue) | LGPL-2.1-or-later | `10ddafa` | No |
| [libusbmuxd](https://github.com/libimobiledevice/libusbmuxd) | LGPL-2.1-or-later | `93eb168` | No |
| [libplist](https://github.com/libimobiledevice/libplist) | LGPL-2.1-or-later | `fe3dc34` | No |
| [libtatsu](https://github.com/libimobiledevice/libtatsu) | LGPL-2.1-or-later | `e7d6ad1` | No |
| [OpenSSL](https://github.com/openssl/openssl) | Apache-2.0 | `openssl-3.5.9` | No |
| [curl](https://github.com/curl/curl) | curl license (MIT-style) | `curl-8_22_0` | No |
| [libzip](https://github.com/nih-at/libzip) | BSD-3-Clause | `v1.11.4` | No |
| [CA certificates](https://curl.se/docs/caextract.html) (`cacert.pem`, from Mozilla) | MPL-2.0 | downloaded at build time | No |

The complete corresponding source code for every binary in a release is this repository at
the release tag plus the upstream revisions above. Run `native/build.sh` to reproduce it.

Firmware lists come from the public [ipsw.me](https://ipsw.me) API, and firmware files are
downloaded directly from Apple's servers. No firmware is redistributed by this project.
