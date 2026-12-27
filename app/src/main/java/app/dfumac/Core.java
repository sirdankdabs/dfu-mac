package app.dfumac;

import android.content.Context;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.regex.Pattern;

/**
 * 应用门面：装配各子系统（USB 监视、固件、下载、恢复），响应 Web UI 的 JSON API 请求，
 * 并把引擎线程的日志与进度转发给恢复状态。
 */
final class Core implements Engine.Listener {
    private static final int LOG_MAX = 3000;
    // 进程中其他部分（WebView/Chromium、GPU）也会向 stderr 写入的噪音日志
    private static final Pattern NOISE_LOG = Pattern.compile(
            "^(\\[(\\d+/\\d+\\.\\d+:)?(INFO|WARNING|ERROR|VERBOSE\\d*):|s_gl|eglMakeCurrent|EGL )");

    private static Core instance;

    static synchronized Core get(Context context) {
        if (instance == null) instance = new Core(context.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final LogStore log = new LogStore(LOG_MAX);
    private final Object jobLock = new Object();   // 下载与恢复互斥
    private final FirmwareApi ipsws;
    private final UsbMonitor usb;
    private final DownloadManager downloads;
    private final RestoreManager restores;

    private Core(Context ctx) {
        this.ctx = ctx;
        File ipswDir = new File(ctx.getExternalFilesDir(null), "ipsw");
        File cacheDir = new File(ctx.getExternalFilesDir(null), "cache");
        ipswDir.mkdirs();
        cacheDir.mkdirs();
        PowerManager.WakeLock wakeLock = ((PowerManager) ctx.getSystemService(Context.POWER_SERVICE))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dfumac:work");
        wakeLock.setReferenceCounted(true);
        UsbManager usbManager = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);

        copyAsset("cacert.pem", new File(ctx.getFilesDir(), "cacert.pem"));

        ipsws = new FirmwareApi(ipswDir);
        usb = new UsbMonitor(ctx, usbManager, log, this::isRestoring);
        downloads = new DownloadManager(ctx, ipswDir, wakeLock, log, jobLock);
        restores = new RestoreManager(ctx, cacheDir, wakeLock, ipsws, downloads, usb, log, jobLock);

        Engine.usbManager = usbManager;
        Engine.listener = this;
        Engine.nativeInit(ctx.getFilesDir().getAbsolutePath(), cacheDir.getAbsolutePath());
        usb.start();
    }

    /** 下载、导入或恢复进行中。 */
    boolean isBusy() {
        return restores.running() || downloads.active();
    }

    boolean isRestoring() {
        return restores.running();
    }

    // ------------------------------------------------------------------ 供 Web UI 使用的 API

    String handle(String method, String path, String body) {
        try {
            Uri uri = Uri.parse("app://x" + path);
            JSONObject b = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
            switch (method + " " + uri.getPath()) {
                case "GET /api/state":
                    return state(Util.parseLong(uri.getQueryParameter("since"))).toString();
                case "GET /api/firmwares":
                    return ipsws.firmwares(uri.getQueryParameter("id")).toString();
                case "GET /api/ipsws":
                    return ipsws.localIpsws().toString();
                case "POST /api/download":
                    downloads.start(b.getString("url"), b.optString("sha1", null), b.optLong("size", 0));
                    break;
                case "POST /api/download/cancel":
                    downloads.cancel();
                    break;
                case "POST /api/restore":
                    restores.start(b.getString("file"), b.optBoolean("erase"), b.optBoolean("dry_run"),
                            b.optBoolean("debug_force"));
                    break;
                case "POST /api/ipsws/delete":
                    if (!ipsws.resolve(b.getString("file")).delete()) throw new IOException("无法删除该文件");
                    break;
                case "POST /api/log/clear":
                    log.clear();
                    break;
                case "POST /api/usb/request":
                    usb.requestPermissionAgain();
                    break;
                default:
                    return error("未找到");
            }
            return "{\"ok\":true}";
        } catch (Exception e) {
            return error(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static String error(String msg) {
        JSONObject o = new JSONObject();
        Util.put(o, "error", msg);
        return o.toString();
    }

    private JSONObject state(long since) throws JSONException {
        JSONObject s = new JSONObject();
        synchronized (jobLock) {   // 让下载/恢复状态来自同一时刻
            JSONObject device = usb.deviceCopy();
            s.put("device", device == null ? JSONObject.NULL : device);
            JSONObject dl = downloads.copy();
            s.put("download", dl == null ? JSONObject.NULL : dl);
            s.put("restore", restores.copy());
        }
        s.put("usb", usb.usbJson());
        JSONArray lines = new JSONArray();
        for (String line : log.since(since)) lines.put(line);
        s.put("log", lines);
        s.put("log_next", log.seq());
        return s;
    }

    /** 用户通过系统文件选择器导入 .ipsw。 */
    void importIpsw(Uri uri) {
        downloads.importFrom(uri);
    }

    // ------------------------------------------------------------------ Engine.Listener

    @Override
    public void onLog(String line) {
        if (NOISE_LOG.matcher(line).find()) return;
        log.add(line);
        restores.onLog(line);
    }

    @Override
    public void onProgress(int step, double progress) {
        restores.onProgress(step, progress);
    }

    private void copyAsset(String asset, File dest) {
        try (InputStream in = ctx.getAssets().open(asset); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException e) {
            log.add("无法复制 " + asset + "：" + e);
        }
    }
}
