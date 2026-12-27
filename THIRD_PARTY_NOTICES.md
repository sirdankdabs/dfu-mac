# 第三方软件

DFU Mac 打包了下列开源组件，它们由 [`native/build.sh`](native/build.sh) 按照其中列出的确切上游版本
为 Android 交叉编译而成。由于 usbmuxd 采用 GPL-3.0 许可证，
本应用整体依照 [GNU General Public License v3.0](LICENSE) 分发。

| 组件 | 许可证 | 来源 | 是否修改 |
|---|---|---|---|
| [idevicerestore](https://github.com/libimobiledevice/idevicerestore) | LGPL-3.0 | `ed14f06` | 是：延长重连超时；iBSS/iBEC 之后接受同连接切换（[补丁](native/patches/idevicerestore-android-timeouts.patch)）；修复 DFU 打开重试的双重释放（[补丁](native/patches/idevicerestore-dfu-open-retry.patch)，移植自 Apache-2.0 许可的 [restorekit](https://github.com/fcjr/restorekit)） |
| [usbmuxd](https://github.com/libimobiledevice/usbmuxd) | GPL-3.0 | `3ded00c` | 是：以线程方式运行；禁用信号处理（见 `native/build.sh`） |
| [libusb](https://github.com/libusb/libusb) | LGPL-2.1-or-later | `abba63e` | 是：Android 设备注入（[补丁](native/patches/libusb-android-inject.patch)） |
| [libirecovery](https://github.com/libimobiledevice/libirecovery) | LGPL-2.1-or-later | `d767ca5` | 否 |
| [libimobiledevice](https://github.com/libimobiledevice/libimobiledevice) | LGPL-2.1-or-later | `fa0f791` | 否 |
| [libimobiledevice-glue](https://github.com/libimobiledevice/libimobiledevice-glue) | LGPL-2.1-or-later | `10ddafa` | 否 |
| [libusbmuxd](https://github.com/libimobiledevice/libusbmuxd) | LGPL-2.1-or-later | `93eb168` | 否 |
| [libplist](https://github.com/libimobiledevice/libplist) | LGPL-2.1-or-later | `fe3dc34` | 否 |
| [libtatsu](https://github.com/libimobiledevice/libtatsu) | LGPL-2.1-or-later | `e7d6ad1` | 否 |
| [OpenSSL](https://github.com/openssl/openssl) | Apache-2.0 | `openssl-3.5.9` | 否 |
| [curl](https://github.com/curl/curl) | curl license（MIT 风格） | `curl-8_22_0` | 否 |
| [libzip](https://github.com/nih-at/libzip) | BSD-3-Clause | `v1.11.4` | 否 |
| [CA 证书](https://curl.se/docs/caextract.html)（`cacert.pem`，来自 Mozilla） | MPL-2.0 | 构建时下载 | 否 |

发行版中每个二进制文件的完整对应源代码，就是本仓库在发行标签处的代码，再加上上述上游版本。
运行 `native/build.sh` 即可复现。

固件列表来自公开的 [ipsw.me](https://ipsw.me) API，固件文件则直接从 Apple 服务器下载。
本项目本身不分发任何固件。
