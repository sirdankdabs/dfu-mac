package app.dfumac;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 轮询 USB 设备（Android 不会通知 libusb，因此每 400 毫秒对比一次设备列表），
 * 申请 USB 权限，并维护处于 DFU/恢复模式的设备信息。
 */
final class UsbMonitor {
    static final int APPLE_VID = 0x05AC;
    /** 请求 USB 权限前的延迟：Android 可能会先弹出自带的“打开方式”提示。 */
    private static final long PERMISSION_DELAY_MS = 2000;
    /** 恢复进行中重复申请权限的间隔：设备每次重新枚举都会换成未授权的新实例。 */
    private static final long PERMISSION_RETRY_MS = 10000;
    private static final String ACTION_USB_PERMISSION = "app.dfumac.USB_PERMISSION";

    private final Context ctx;
    private final UsbManager usb;
    private final LogStore log;
    private final BooleanSupplier isRestoring;

    // 共享状态（由 "this" 守护）
    private final Map<String, Boolean> devices = new HashMap<>();   // 设备名 -> 是否已授权
    private final Set<String> attached = new HashSet<>();           // 已上报给 libusb 的设备
    private final Set<String> permissionAsked = new HashSet<>();
    private final Map<String, Long> firstSeen = new HashMap<>();
    private final Map<String, Long> lastAsk = new HashMap<>();
    /** 上一次轮询看到的 PID：同一 bus/addr 被重新枚举时 PID 会变（f014 → 1881 → 1281）。 */
    private final Map<String, Integer> pids = new HashMap<>();
    private JSONObject device;
    /** 上次写进日志的设备摘要，用于只在设备信息变化时输出一行。 */
    private String deviceSummary;

    private final BroadcastReceiver permissionResult = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            log.add("[USB] 权限" + (granted ? "已授予 " : "被拒绝 ") + (d == null ? "未知设备" : d.getDeviceName()));
        }
    };

    UsbMonitor(Context ctx, UsbManager usb, LogStore log, BooleanSupplier isRestoring) {
        this.ctx = ctx;
        this.usb = usb;
        this.log = log;
        this.isRestoring = isRestoring;
    }

    // RECEIVER_NOT_EXPORTED 是 API 33 才有的参数；30–32 上只能用两参数版本
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    void start() {
        IntentFilter f = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(permissionResult, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            ctx.registerReceiver(permissionResult, f);
        }
        Util.startThread("usb-monitor", this::monitorLoop);
        Util.startThread("device-poller", this::pollerLoop);
    }

    /** 供 Web UI 构建 /api/state 用的 USB 列表快照。 */
    synchronized JSONArray usbJson() throws JSONException {
        JSONArray arr = new JSONArray();
        for (Map.Entry<String, Boolean> e : devices.entrySet()) {
            JSONObject o = new JSONObject();
            Util.put(o, "name", e.getKey());
            Util.put(o, "permission", e.getValue());
            arr.put(o);
        }
        return arr;
    }

    /** 处于 DFU/恢复模式的设备信息；没有则返回 null。 */
    synchronized JSONObject deviceCopy() throws JSONException {
        return device == null ? null : new JSONObject(device.toString());
    }

    synchronized boolean hasDevice() {
        return device != null;
    }

    /** 用户在界面点“再次请求权限”：清空记录，轮询线程会重新申请。 */
    synchronized void requestPermissionAgain() {
        permissionAsked.clear();
        firstSeen.clear();
        lastAsk.clear();
    }

    /** 恢复开始后 USB 被 idevicerestore 独占，清掉过期信息，避免界面继续显示旧状态。 */
    synchronized void onRestoreStarted() {
        device = null;
        deviceSummary = null;
    }

    private void monitorLoop() {
        while (true) {
            Map<String, UsbDevice> now = new HashMap<>();
            for (UsbDevice d : usb.getDeviceList().values()) {
                if (d.getVendorId() == APPLE_VID) now.put(d.getDeviceName(), d);
            }
            // 设备可能在同一 bus/addr 上重新枚举（Port DFU → DFU → Recovery），这时名字不变、
            // 只有 PID 会变。注意 UsbManager.getDeviceList() 每次调用都会新建 UsbDevice 对象，
            // 不能用对象身份比较（那会每个轮询周期都误判一次重新枚举）。
            List<String> replaced = new ArrayList<>();
            List<String> discovered = new ArrayList<>();
            synchronized (this) {
                for (Map.Entry<String, UsbDevice> e : now.entrySet()) {
                    Integer oldPid = pids.get(e.getKey());
                    if (oldPid == null) {
                        discovered.add(e.getKey());
                    } else if (oldPid != e.getValue().getProductId()) {
                        replaced.add(e.getKey());
                    }
                }
                pids.clear();
                for (Map.Entry<String, UsbDevice> e : now.entrySet()) {
                    pids.put(e.getKey(), e.getValue().getProductId());
                }
            }
            for (String name : replaced) {
                if (!attached.remove(name)) continue;
                int[] ba = busAddr(name);
                if (ba != null) Engine.nativeDeviceDetached(ba[0], ba[1]);
                UsbDevice d = now.get(name);
                log.add(String.format("[USB] 重新枚举 %s（PID 变为 %04x）", name,
                        d == null ? 0 : d.getProductId()));
            }
            for (String name : discovered) {
                UsbDevice d = now.get(name);
                if (d != null) {
                    log.add(String.format("[USB] 发现 %s（%04x:%04x）%s", name, d.getVendorId(),
                            d.getProductId(), usb.hasPermission(d) ? "已授权" : "未授权"));
                }
            }
            boolean restoring = isRestoring.getAsBoolean();
            Map<String, Boolean> status = new HashMap<>();
            for (UsbDevice d : now.values()) {
                String name = d.getDeviceName();
                boolean perm = usb.hasPermission(d);
                status.put(name, perm);
                if (perm && !attached.contains(name)) {
                    int[] ba = busAddr(name);
                    if (ba != null) {
                        log.add(String.format("[USB] 已连接 %s（%04x:%04x）", name, d.getVendorId(), d.getProductId()));
                        Engine.nativeDeviceAttached(ba[0], ba[1]);
                        attached.add(name);
                    }
                } else if (!perm) {
                    // permissionAsked / firstSeen / lastAsk 也会被 JS 线程（“再次请求权限”）访问，统一加锁
                    long nowMs = System.currentTimeMillis();
                    boolean ask = false;
                    boolean retry = false;
                    synchronized (this) {
                        Long seen = firstSeen.get(name);
                        if (seen == null) {
                            firstSeen.put(name, nowMs);
                        } else if (nowMs - seen >= PERMISSION_DELAY_MS) {
                            Long prev = lastAsk.get(name);
                            // 恢复过程中设备会被反复重新枚举，用户很容易错过弹窗，因此持续重试
                            if (prev == null || (restoring && nowMs - prev >= PERMISSION_RETRY_MS)) {
                                retry = prev != null;
                                lastAsk.put(name, nowMs);
                                permissionAsked.add(name);
                                ask = true;
                            }
                        }
                    }
                    if (ask) requestPermission(d, retry);
                }
            }
            for (String name : new HashSet<>(attached)) {
                if (!now.containsKey(name) || !Boolean.TRUE.equals(status.get(name))) {
                    int[] ba = busAddr(name);
                    if (ba != null) Engine.nativeDeviceDetached(ba[0], ba[1]);
                    attached.remove(name);
                    log.add("[USB] 已断开 " + name);
                }
            }
            synchronized (this) {
                permissionAsked.retainAll(now.keySet());
                firstSeen.keySet().retainAll(now.keySet());
                lastAsk.keySet().retainAll(now.keySet());
                devices.clear();
                devices.putAll(status);
            }
            Util.sleep(400);
        }
    }

    private void requestPermission(UsbDevice d, boolean retry) {
        log.add(String.format("[USB] 申请 %s（%04x:%04x）的权限：请在弹窗中勾选“一律允许”%s",
                d.getDeviceName(), d.getVendorId(), d.getProductId(), retry ? "（重试）" : ""));
        if (isRestoring.getAsBoolean()) {
            Vibrator v = ctx.getSystemService(Vibrator.class);
            if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[] {0, 400, 200, 400}, -1));
        }
        Intent i = new Intent(ACTION_USB_PERMISSION).setPackage(ctx.getPackageName());
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, i,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        usb.requestPermission(d, pi);
    }

    private static int[] busAddr(String name) {
        String[] p = name.split("/");  // /dev/bus/usb/001/002
        try {
            return new int[] {Integer.parseInt(p[p.length - 2]), Integer.parseInt(p[p.length - 1])};
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void pollerLoop() {
        while (true) {
            boolean busy = isRestoring.getAsBoolean();
            boolean anyAttached;
            synchronized (this) {
                anyAttached = devices.containsValue(true);
            }
            if (!busy) {
                JSONObject info = null;
                if (anyAttached) {
                    String json = Engine.nativeQueryDevice();
                    if (json != null) {
                        try {
                            info = new JSONObject(json);
                        } catch (JSONException ignored) {
                        }
                    }
                }
                String summary = null;
                boolean gone = false;
                synchronized (this) {
                    device = info;
                    if (info == null) {
                        if (deviceSummary != null) {
                            deviceSummary = null;
                            gone = true;
                        }
                    } else {
                        String s = describe(info);
                        if (!s.equals(deviceSummary)) {
                            deviceSummary = s;
                            summary = s;
                        }
                    }
                }
                if (summary != null) log.add("[USB] 设备信息：" + summary);
                else if (gone) log.add("[USB] 设备已不在 DFU/恢复模式");
            }
            Util.sleep(1500);
        }
    }

    /** 设备模式/型号/标识的一行摘要，用于判断设备是否换了模式重新出现。 */
    private static String describe(JSONObject info) {
        StringBuilder sb = new StringBuilder();
        sb.append(info.optString("NAME", info.optString("PRODUCT", "?")))
          .append("（").append(info.optString("MODE", "?")).append("）");
        String product = info.optString("PRODUCT");
        if (!product.isEmpty()) sb.append(" · ").append(product);
        String cpid = info.optString("CPID");
        if (!cpid.isEmpty()) sb.append(" · CPID ").append(cpid);
        String ecid = info.optString("ECID");
        if (!ecid.isEmpty()) sb.append(" · ECID ").append(ecid);
        return sb.toString();
    }
}
