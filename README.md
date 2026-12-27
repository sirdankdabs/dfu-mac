# DFU Mac

**用一部 Android 手机，让处于 DFU 模式的 Apple silicon Mac 复活或重装系统。**
不需要第二台 Mac，不需要 PC，不需要 Apple Configurator：只要一部手机和一根 USB‑C 数据线。

<p align="center"><img src="docs/screenshot.png" alt="DFU Mac 截图" width="320"></p>

```
Android 手机 ──USB‑C 转 USB‑C 数据线──▶ Mac（DFU 口）
      │
      └─ 联网：下载 macOS IPSW 固件，并向 Apple 申请签名
```

> [!WARNING]
> 刷机固件本质上存在风险。**抹掉并恢复**会清空 Mac 磁盘；**恢复（保留数据）**虽然保留数据但无法保证。
> 请提前尽量备份。本项目按"现状"提供，不作任何担保（见 [LICENSE](LICENSE)）。本项目与 Apple 公司无关联，也未获其认可。

## 硬件要求

- Android 11 及以上、64 位 ARM（近几年绝大多数手机），带支持主机模式（OTG）的 USB‑C 口。
- 手机上约 **60 GB 可用空间**：macOS IPSW 约 20–25 GB。
- 一根 USB‑C 转 USB‑C **数据线**。仅充电的线不行；不要用雷雳线。
- 一台 Apple silicon（M1 及以后）的 Mac。
- 手机能上网，最好走 Wi‑Fi。

## 安装

1. 打开仓库的 **Actions** 页面（[最新一次 Android APK 构建](../../actions/workflows/android.yml)），进入最近一次成功的运行，在页面底部 **Artifacts** 区域下载 **DFU-Mac-apk**，解压得到 `DFU-Mac.apk`。
2. 在手机上打开它，按提示允许浏览器或文件管理器"安装未知应用"。
3. 如弹出 Play Protect 警告，选择"仍要安装"。本应用不在 Play 商店上架。

也可用 USB 调试安装：

```bash
adb install DFU-Mac.apk
```

> [!NOTE]
> **覆盖安装**：自 **1.0.1** 起，所有构建（含 CI）使用同一签名密钥，可以直接在旧版本上覆盖升级。
> 1.0.0 及更早版本签名不同，覆盖升级前需要先卸载旧版本。

## 使用

1. 打开 **DFU Mac**，下载推荐固件（可先下载，再连接 Mac）。如果已有 `.ipsw` 文件，点"导入已下载的 IPSW"。
2. 把数据线接到 Mac 的 **DFU 口**。DFU 口的位置见 Apple 官方
   [DFU 端口列表](https://support.apple.com/zh-cn/120694)；MacBook 上通常是离转轴/MagSafe 最近的那个左侧 USB‑C 口。
3. 让 Mac 进入 DFU 模式：
   - **MacBook Air / Pro**：关机后按住 **电源 + 左 Control + 左 Option + 右 Shift** 约 10 秒；松开三颗键、继续按住电源，直到应用显示"DFU"。
   - **Mac mini / iMac / Mac Studio / Mac Pro**：拔掉电源 10 秒，按住 **电源键**的同时插回电源并保持按住，直到应用显示"DFU"。

   进入 DFU 后 Mac 屏幕保持黑屏。
4. 当 Android 询问是否打开 **DFU Mac** 或授予 USB 权限时，勾选"一律允许"并点"确定"。
5. 先点**"测试（不改动任何东西）"**：它只通过 USB 读取 Mac 信息、校验固件并向 Apple 申请签名，不会向 Mac 写入任何内容。
6. 选择**「恢复（保留数据）」**并点**开始**。若恢复失败，再改用**「抹掉并恢复」**。
7. **头几分钟请盯着手机。** Mac 会重连 2–3 次，Android 每次都可能再弹一次 USB 权限请求，手机会震动提醒，需在 3 分钟内点允许。

一次完整恢复通常需要 15–40 分钟。期间保持应用打开、线缆连接。

## 故障排除

| 问题 | 处理建议 |
|---|---|
| "已连接 Apple 设备，但未处于 DFU 模式" | 重试按键组合。Mac 屏幕必须全程保持黑屏。 |
| 完全检测不到设备 | 换一根（数据）线并确认插的是 DFU 口。三星手机请关闭"自动拦截器"（设置 → 安全与隐私）。若出现"USB 用途"通知，把"USB 由谁控制"设为"此手机"。 |
| "等待设备…"之后恢复失败 | 多数是没及时同意 USB 权限弹窗。重试并每次都点允许。 |
| 其他问题 | 点日志区的"复制"，然后[提交 issue](../../issues) 并附上日志。 |

恢复中途失败时，Mac 通常会自己回到 DFU 或恢复模式，直接重试即可。

## 工作原理

与 iOS 不同，Android 允许应用通过
[USB 主机 API](https://developer.android.com/develop/connectivity/usb/host) 直接与任意 USB 设备通信。
DFU Mac 将 [idevicerestore](https://github.com/libimobiledevice/idevicerestore) 及 libimobiledevice
整套工具链交叉编译到 Android，并做了如下适配：

- **libusb**（[补丁](native/patches/libusb-android-inject.patch)）：应用无法打开
  `/dev/bus/usb`，也收不到 udev 事件，因此每次设备打开都委托给 Java 层
  （`UsbManager.openDevice`），插入/拔出事件由 Java 层注入。
- **usbmuxd**：作为应用内的一个线程运行，监听私有 UNIX socket。
- **idevicerestore**（[补丁](native/patches/idevicerestore-android-timeouts.patch)）：延长重连
  超时（10–60 秒 → 3 分钟），给用户留出点允许 USB 权限弹窗的时间。

UI 是单个 HTML 页面（[`app/src/main/assets/index.html`](app/src/main/assets/index.html)），
运行在 WebView 中，页面通过 `window.DFU`（[`MainActivity.Bridge`](app/src/main/java/app/dfumac/MainActivity.java)）
调用 [`Core.java`](app/src/main/java/app/dfumac/Core.java) 的小型 JSON API；
JNI 桥在 [`native/engine/dfuengine.c`](native/engine/dfuengine.c)。

**DFU 切 Recovery 不再要求断开 USB**：Apple silicon Mac 的 DFU 经 KIS "Debug USB" 呈现，
发送 iBSS 后设备可以不重新枚举 USB，直接在同一连接上以恢复模式应答。上游
`e201b9f "dfu: Don't require a disconnect after iBSS"` 处理的是"先收到 USB 事件、再确认恢复
模式"的情况；对本项目更关键的"完全不重新枚举、没有任何 USB 事件"的路径由下方补丁另行放开
（详见修复记录 1.0.2）。

## 项目结构

```
app/                           Android 应用
  src/main/java/app/dfumac/
    MainActivity.java          WebView 容器与 window.DFU 桥接（JS ↔ Java）
    Core.java                  门面：装配子系统、响应 Web UI 的 JSON API
    UsbMonitor.java            USB 轮询、权限申请、DFU 设备信息
    FirmwareApi.java           ipsw.me 固件查询与本机 IPSW 管理
    DownloadManager.java       IPSW 下载（断点续传）与导入
    RestoreManager.java        恢复流程与进度
    Engine.java                libdfuengine.so 的 JNI 声明
    EngineService.java         前台服务，保持进程存活
    LogStore.java              Web UI 增量拉取用的日志缓冲
    Util.java                  各子系统共用的小工具
  src/main/assets/index.html   单页 UI
  src/main/res/                图标、主题、字符串、USB 设备过滤（xml/device_filter.xml）
native/
  build.sh                     交叉编译全部原生依赖（arm64-v8a）
  engine/dfuengine.c           JNI 桥：libusb 注入、usbmuxd 线程、日志转发
  patches/                     libusb 与 idevicerestore 的 Android 补丁
signing/                       随仓库分发的发布签名（PKCS12）
docs/                          截图
.github/workflows/             CI：交叉编译 + 打包 APK
```

## 修复记录（本维护版）

本仓库在原 DFU Mac 1.0.0 基础上做了以下修复与改进（1.0.1）：

1. **DFU → Recovery 同连接切换修复**
   [native/build.sh](native/build.sh) 中 idevicerestore 的固定版本从 `4b3e847` 前移到
   `ed14f06`，包含：
   - `e201b9f` "dfu: Don't require a disconnect after iBSS"——DFU 下发送 iBSS 后，设备
     经由同一 USB 连接直接以恢复模式应答时，旧版会死等一次永远不会发生的 USB 断开并报错
     "Device did not disconnect" 中止恢复；新版接受这种切换并复用同一连接继续。
   - `ed14f06` "Re-detect device mode after long-running preparation steps"——解压
     IPSW（20+ GB）等耗时步骤之后重新探测设备模式（最多等 60 秒），避免设备中途重启后
     拿着过期模式继续执行而失败。
   - 另含若干上游崩溃/内存修复（ipsw zip use‑after‑free、进度条初始化竞态等）。
   配套地，[idevicerestore-android-timeouts.patch](native/patches/idevicerestore-android-timeouts.patch)
   在新版本上重新生成（与上游修复改动相邻行），放宽 Android 上各阶段的重连等待（3 分钟；进入
   恢复模式 8 分钟），并在 iBSS 之后 3 分钟内没有任何 USB 事件时按"同一连接切换"继续——
   上游 e201b9f 只覆盖"先收到事件、后确认恢复模式"的路径，真正不重新枚举的 KIS 设备仍会报
   "Device did not disconnect"（1.0.2 修复，见下）。
2. **Android CI 流水线**
   新增 [.github/workflows/android.yml](.github/workflows/android.yml)：ubuntu‑latest 上安装
   JDK 17 与 NDK r30（30.0.16248370）/platform 36/build‑tools 36，运行 `native/build.sh`
   交叉编译 arm64‑v8a 原生库，再 `./gradlew assembleRelease` 打包，并把
   `DFU-Mac.apk` 作为 Artifact 上传（可用手动 workflow_dispatch 在任意分支触发）。本条含一处
   修复：发布签名密钥的路径需相对仓库根解析（`rootProject.file`），否则 `validateSigningRelease`
   在 CI 上找不到密钥库而失败。
3. **稳定签名，支持覆盖安装**
   新增随仓库分发的发布密钥（`signing/dfumac-release.p12` + `keystore.properties`，PKCS12，
   别名 `dfumac`），CI 与本地构建共用同一签名，1.0.1 及以后的 APK 可以互相覆盖安装。
   该密钥仅用于侧载分发；若仓库转公开或密钥泄露请自行更换（更换后使用者需卸载重装一次）。
4. **全量中文化**
   应用界面、通知与文档全部翻译为简体中文（「恢复（保留数据）」对应 Revive，
   「抹掉并恢复」对应 Restore），应用内展示本仓库地址。
5. **健壮性：固件查询重试与失败重试体验**
   固件列表查询（ipsw.me）改为 3 次递增退避重试，失败时明确提示检查网络、或改用
   「导入已下载的 IPSW」；IPSW 下载本身支持断点续传（`.part` + HTTP Range，断网/暂停后
   重新下载会从断点继续）；恢复失败时提示 Mac 通常已自动回到 DFU/恢复模式、IPSW 已保留，
   直接重试即可，不会重新下载固件。
6. **版本**
   versionName `1.0.1`，versionCode `2`。

### 1.0.2

- **iBSS 之后不重新枚举的设备不再误报**：部分 Apple silicon Mac（KIS "Debug USB"）在 iBSS
  上传完成后既不重新枚举、也不产生任何 USB 事件。1.0.1 会在 10 秒后报
  `Device did not disconnect. Possibly invalid iBSS.` 并中止。现在把该等待放宽到 3 分钟
  （兼顾 Android 的 USB 权限弹窗）；仍然没有任何事件时按"同一连接切换到恢复模式"继续，
  并在日志中输出 `Device kept the DFU connection after iBSS, assuming recovery mode.`。
  同时为 iBSS 之后重开设备补上返回值检查，避免拿空句柄去取 ApNonce。
- versionName `1.0.2`，versionCode `3`。

### 1.0.3

- **Port DFU 阶段的两个真实缺陷**（对应 A18 Pro 机型"iBSS 上传 100% 后 Mac 直接退出 DFU"）：
  - 上游 #841：Port DFU 分支在发送 Ace3 后没有持有 `device_event_mutex` 就
    `cond_wait_timeout()`/`mutex_unlock()`，属于未定义行为，断开/重连事件可能被漏掉。
    现在与恢复流程一致：先加锁再发送、等待。
  - Port DFU 上报的 ECID 是一次性的，真实设备重新出现时 ECID 会变。若断开事件没带上
    Port DFU 模式，`client->ecid` 会停在旧值：设备重连被忽略，iBSS 也会按错误 ECID 签名，
    设备拒绝启动并直接重启。现在设备已断开/仍处于 Port DFU 时采用新出现的 ECID，并记录
    `Device ECID changed from … to …`。
- **日志与排查增强**（针对"上传 100% 之后静默卡住"）：
  - iBSS/iBEC 之后的等待改为分片等待，每 30 秒输出一次 `still waiting, up to N s left`，
    设备模式一变立刻打印 `device is now in X mode after N s`，不再出现长时间无输出的空白；
  - USB 层记录每一次枚举（`发现 /dev/bus/usb/001/002（05ac:f014）未授权`）、权限授予/拒绝、
    同一 bus/addr 的重新枚举（`重新枚举 …`）、`设备信息：Mac17,5（DFU）…` 变化以及断开；
  - 恢复过程中若设备以未授权状态重新出现，每 10 秒重试一次权限请求并震动提醒；
  - 恢复开始时清掉过期设备信息，界面显示"Mac 已暂时断开，等待它重新连接（最多 3 分钟）"；
  - 应用自己产生的日志行自动补时间戳，便于和原生库输出对齐成一条时间线。
- Port DFU 阶段新增 `Port DFU identity matched: bdid 0x…, cpid 0x…` 与重连后的
  `Device is back in DFU mode, ECID …`，便于核对机型与固件是否匹配。
- versionName `1.0.3`，versionCode `4`。

### 1.0.4

- **审计问题修复**：
  - WebView 增加导航拦截：只放行 `file:///android_asset/`，其余链接交给系统浏览器。此前导航到远程页面后
    `window.DFU` 桥接依然有效，那个页面可以删除固件、发起下载或恢复；
  - 固件列表查询改为后台线程 + 10 分钟缓存（失败 15 秒后可重试），`/api/firmwares` 立即返回
    `{"pending":true}`，界面自动轮询结果，不再把 JS 线程阻塞最长约两分钟；
  - IPSW 扩展名大小写不敏感，`.IPSW` 导入后不会再从列表里"消失"；
  - 屏幕常亮只在下装/恢复进行时开启，空闲不再耗电；
  - Gradle wrapper 下载超时 10 s → 60 s、失败重试 3 次，慢网不再直接构建失败；
  - CI 增加 `lintRelease` 与 `apksigner verify`，静态检查或签名异常会阻断产物。
- versionName `1.0.4`，versionCode `5`。

### 1.0.5

- **修复 1.0.4 引入的 USB 事件风暴**：1.0.4 用 `UsbDevice` 对象身份判断"同一 bus/addr 重新枚举"，
  但 `UsbManager.getDeviceList()` 每次调用都会新建对象，导致每 400 ms 误报一次重新枚举，
  不断向 libusb 补发断开/连接事件。Port DFU 阶段因此在设备刚断开时就判成"没有回来"并退出 -2。
  现在改为比较 **PID**（`f014 → 1881 → 1281`），且只有真正处于已连接状态时才补发断开事件。
- versionName `1.0.5`，versionCode `6`。

### 1.0.6

- **iBSS 阶段的诊断增强**（定位 A18 Pro 机型"iBSS 上传后 2 分钟才掉线、从未进入恢复模式"）：
  - Port DFU 成功后读取并记录真实 AP 的 `cpid` / `bdid`（`AP in DFU mode: cpid …, bdid …`），
    可与下面的 build identity 对照；两者不一致时设备会拒绝启动 iBSS；
  - 记录所选 build identity 的 `ApBoardID` / `ApChipID` / `ApSecurityDomain`；
  - USB 连接/断开事件从 DEBUG 提升为 INFO，日志中可直接看到设备每次以什么模式、哪个 ECID 出现。
- versionName `1.0.6`，versionCode `7`。

## 从源码构建

环境要求：JDK 17+，Android SDK（NDK r30、platform 36），以及
`git autoconf automake libtool pkg-config cmake ninja perl`。Linux 与 macOS 均可
（CI 就是 ubuntu-latest，见上面的流水线）。macOS（Homebrew）：

```bash
brew install openjdk@21 autoconf automake libtool pkg-config cmake ninja
brew install --cask android-commandlinetools
sdkmanager "ndk;30.0.16248370" "platforms;android-36" "build-tools;36.0.0"
```

然后：

```bash
export ANDROID_HOME=/path/to/android/sdk
./native/build.sh          # OpenSSL、curl、libzip、libusb、libimobiledevice、usbmuxd、idevicerestore（约 15 分钟）
./gradlew assembleRelease  # → app/build/outputs/apk/release/app-release.apk
```

签名信息在 `keystore.properties`（随仓库分发，见修复记录第 3 条）；想换成自己的密钥，
直接替换该文件与 `signing/` 下的密钥库即可。

## 许可证

[GPL-3.0](LICENSE)。捆绑组件及其许可证见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
Mac、macOS 和 Apple silicon 是 Apple Inc. 的商标。本项目为个人维护版本，
仓库地址：https://github.com/nq9831-ops/dfu-mac
