package app.dfumac;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.BatteryManager;
import android.os.PowerManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;

/** 恢复流程：校验电量、调用 idevicerestore，并对外暴露恢复进度。 */
final class RestoreManager {
    private static final String[] STEP_LABELS = {
            "正在检测", "正在准备", "正在发送文件系统", "正在校验文件系统",
            "正在更新固件", "正在更新基带", "正在更新组件固件",
            "正在发送镜像",
    };

    private final Context ctx;
    private final File cacheDir;
    private final PowerManager.WakeLock wakeLock;
    private final FirmwareApi ipsws;
    private final DownloadManager downloads;
    private final UsbMonitor usb;
    private final LogStore log;
    private final Object lock;   // 与 DownloadManager 共用：下载与恢复互斥

    // 共享状态（由 lock 守护）
    private JSONObject restore = idle();

    RestoreManager(Context ctx, File cacheDir, PowerManager.WakeLock wakeLock, FirmwareApi ipsws,
                   DownloadManager downloads, UsbMonitor usb, LogStore log, Object lock) {
        this.ctx = ctx;
        this.cacheDir = cacheDir;
        this.wakeLock = wakeLock;
        this.ipsws = ipsws;
        this.downloads = downloads;
        this.usb = usb;
        this.log = log;
        this.lock = lock;
    }

    boolean running() {
        synchronized (lock) {
            return "running".equals(restore.optString("status"));
        }
    }

    JSONObject copy() throws JSONException {
        synchronized (lock) {
            return new JSONObject(restore.toString());
        }
    }

    void start(String fileName, boolean erase, boolean dryRun, boolean debugForce) throws IOException {
        File ipsw = ipsws.resolve(fileName);
        if (!dryRun) checkBattery();
        synchronized (lock) {
            if (running()) throw new IOException("已有恢复正在进行");
            if (downloads.active()) throw new IOException("请等待下载或导入完成");
            // 仅调试构建：让测试在没有连接 Mac 的情况下也能驱动引擎
            boolean force = debugForce
                    && (ctx.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            if (!usb.hasDevice() && !force) throw new IOException("未连接处于 DFU 模式的 Mac");
            usb.onRestoreStarted();
            restore = idle();
            Util.put(restore, "status", "running");
            Util.put(restore, "step", dryRun ? "正在测试…" : "正在启动…");
            Util.put(restore, "file", ipsw.getName());
            Util.put(restore, "erase", erase);
            Util.put(restore, "dry_run", dryRun);
            Util.put(restore, "started", System.currentTimeMillis() / 1000.0);
        }
        EngineService.start(ctx);
        Util.startThread("restore", () -> run(ipsw, erase, dryRun));
    }

    /** 恢复进行时，idevicerestore 的输出行就是当前“步骤”。 */
    void onLog(String line) {
        synchronized (lock) {
            if (running() && !line.startsWith("[") && !line.startsWith("DEBUG")) {
                Util.put(restore, "step", line);
            }
        }
    }

    void onProgress(int step, double progress) {
        synchronized (lock) {
            if (!running()) return;
            Util.put(restore, "progress", Math.max(0, Math.min(1, progress)));
            if (step >= 0 && step < STEP_LABELS.length) Util.put(restore, "step", STEP_LABELS[step]);
        }
    }

    private void run(File ipsw, boolean erase, boolean dryRun) {
        wakeLock.acquire(3 * 60 * 60 * 1000L);
        log.add("$ idevicerestore " + (erase ? "-e " : "") + (dryRun ? "-t " : "") + ipsw.getName());
        int code;
        try {
            code = Engine.nativeRestore(ipsw.getAbsolutePath(), cacheDir.getAbsolutePath(), erase, dryRun);
        } finally {
            wakeLock.release();
        }
        log.add("[idevicerestore 已退出，退出码 " + code + "]");
        synchronized (lock) {
            if (code == 0) {
                Util.put(restore, "status", "done");
                Util.put(restore, "progress", 1.0);
                Util.put(restore, "step", dryRun
                        ? "测试通过：Mac、固件和 Apple 签名均正常。"
                        : "恢复完成！");
            } else {
                Util.put(restore, "status", "error");
                Util.put(restore, "step", (dryRun ? "测试失败" : "失败") + "（退出码 " + code + "）。"
                        + "Mac 通常会自动回到 DFU/恢复模式，等它重新连接后可直接重试"
                        + "（IPSW 已保留，无需重新下载）。请查看日志。");
            }
        }
    }

    /** Mac 可能通过数据线从手机取电；电量过低时不要开始恢复。 */
    private void checkBattery() throws IOException {
        BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
        int level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if (level > 0 && level < 30 && !bm.isCharging()) {
            throw new IOException("当前电量 " + level + "%。开始前请先充电到 30% 以上。");
        }
    }

    private static JSONObject idle() {
        JSONObject r = new JSONObject();
        Util.put(r, "status", "idle");
        Util.put(r, "progress", JSONObject.NULL);
        Util.put(r, "step", JSONObject.NULL);
        Util.put(r, "file", JSONObject.NULL);
        Util.put(r, "erase", false);
        Util.put(r, "dry_run", false);
        Util.put(r, "started", JSONObject.NULL);
        return r;
    }
}
