package app.dfumac;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.PowerManager;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * App state and logic: watches USB, queries the Mac, downloads firmware and runs the restore.
 * The web UI (assets/index.html) talks to it through {@link #handle}, a small JSON API.
 */
final class Core implements Engine.Listener {
    static final int APPLE_VID = 0x05AC;
    private static final String IPSW_API = "https://api.ipsw.me/v4/device/";
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z]+\\d+,\\d+");
    // Noise from other parts of the process that also write to stderr (WebView/Chromium, GPU)
    private static final Pattern NOISE_LOG = Pattern.compile(
            "^(\\[(\\d+/\\d+\\.\\d+:)?(INFO|WARNING|ERROR|VERBOSE\\d*):|s_gl|eglMakeCurrent|EGL )");
    /** Delay before asking for USB permission: Android may show its own "open with" prompt first. */
    private static final long PERMISSION_DELAY_MS = 2000;
    private static final int LOG_MAX = 3000;
    private static final String ACTION_USB_PERMISSION = "app.dfumac.USB_PERMISSION";
    private static final String[] STEP_LABELS = {
            "Detecting", "Preparing", "Sending filesystem", "Verifying filesystem",
            "Updating firmware", "Updating baseband", "Updating component firmware",
            "Sending images",
    };

    private static Core instance;

    static synchronized Core get(Context context) {
        if (instance == null) instance = new Core(context.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final UsbManager usb;
    private final File ipswDir, cacheDir;
    private final PowerManager.WakeLock wakeLock;

    // Shared state (guarded by "this")
    private JSONObject device;
    private JSONObject download;
    private JSONObject restore = idleRestore();
    private final ArrayDeque<String> log = new ArrayDeque<>();
    private long logSeq;
    private final Map<String, Boolean> usbDevices = new HashMap<>();   // device name -> has permission
    private final Set<String> attached = new HashSet<>();              // already reported to libusb
    private final Set<String> permissionAsked = new HashSet<>();
    private final Map<String, Long> firstSeen = new HashMap<>();
    private volatile boolean cancelDownload;

    private Core(Context ctx) {
        this.ctx = ctx;
        usb = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        ipswDir = new File(ctx.getExternalFilesDir(null), "ipsw");
        cacheDir = new File(ctx.getExternalFilesDir(null), "cache");
        ipswDir.mkdirs();
        cacheDir.mkdirs();
        wakeLock = ((PowerManager) ctx.getSystemService(Context.POWER_SERVICE))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dfumac:work");
        wakeLock.setReferenceCounted(true);

        copyAsset("cacert.pem", new File(ctx.getFilesDir(), "cacert.pem"));
        Engine.usbManager = usb;
        Engine.listener = this;
        Engine.nativeInit(ctx.getFilesDir().getAbsolutePath(), cacheDir.getAbsolutePath());

        startThread("usb-monitor", this::usbMonitorLoop);
        startThread("device-poller", this::devicePollerLoop);
    }

    synchronized boolean isBusy() {
        return "running".equals(restore.optString("status"))
                || downloadActive();
    }

    /** Download or import in progress (they share the same progress bar). */
    private synchronized boolean downloadActive() {
        if (download == null) return false;
        String st = download.optString("status");
        return "running".equals(st) || "checking".equals(st) || "copying".equals(st);
    }

    // ------------------------------------------------------------------ USB

    /** Android doesn't notify libusb, so we diff the USB device list every 400 ms. */
    private void usbMonitorLoop() {
        while (true) {
            Map<String, UsbDevice> now = new HashMap<>();
            for (UsbDevice d : usb.getDeviceList().values()) {
                if (d.getVendorId() == APPLE_VID) now.put(d.getDeviceName(), d);
            }
            Map<String, Boolean> status = new HashMap<>();
            for (UsbDevice d : now.values()) {
                String name = d.getDeviceName();
                boolean perm = usb.hasPermission(d);
                status.put(name, perm);
                if (perm && !attached.contains(name)) {
                    int[] ba = busAddr(name);
                    if (ba != null) {
                        addLog(String.format("[USB] Connected %s (PID 0x%04x)", name, d.getProductId()));
                        Engine.nativeDeviceAttached(ba[0], ba[1]);
                        attached.add(name);
                    }
                } else if (!perm && !permissionAsked.contains(name)) {
                    Long seen = firstSeen.get(name);
                    if (seen == null) {
                        firstSeen.put(name, System.currentTimeMillis());
                    } else if (System.currentTimeMillis() - seen >= PERMISSION_DELAY_MS) {
                        permissionAsked.add(name);
                        requestPermission(d);
                    }
                }
            }
            for (String name : new HashSet<>(attached)) {
                if (!now.containsKey(name) || !Boolean.TRUE.equals(status.get(name))) {
                    int[] ba = busAddr(name);
                    if (ba != null) Engine.nativeDeviceDetached(ba[0], ba[1]);
                    attached.remove(name);
                    addLog("[USB] Disconnected " + name);
                }
            }
            permissionAsked.retainAll(now.keySet());
            firstSeen.keySet().retainAll(now.keySet());
            synchronized (this) {
                usbDevices.clear();
                usbDevices.putAll(status);
            }
            sleep(400);
        }
    }

    private void requestPermission(UsbDevice d) {
        boolean restoring;
        synchronized (this) {
            restoring = "running".equals(restore.optString("status"));
        }
        if (restoring) {
            addLog("[USB] Android is asking for permission to use the Mac: accept the prompt");
            android.os.Vibrator v = ctx.getSystemService(android.os.Vibrator.class);
            if (v != null) v.vibrate(android.os.VibrationEffect.createWaveform(new long[]{0, 400, 200, 400}, -1));
        }
        Intent i = new Intent(ACTION_USB_PERMISSION).setPackage(ctx.getPackageName());
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, i,
                PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        usb.requestPermission(d, pi);
    }

    private static int[] busAddr(String name) {
        String[] p = name.split("/");  // /dev/bus/usb/001/002
        try {
            return new int[]{Integer.parseInt(p[p.length - 2]), Integer.parseInt(p[p.length - 1])};
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void devicePollerLoop() {
        while (true) {
            boolean restoring;
            boolean anyAttached;
            synchronized (this) {
                restoring = "running".equals(restore.optString("status"));
                anyAttached = usbDevices.containsValue(true);
            }
            if (!restoring) {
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
                synchronized (this) {
                    device = info;
                }
            }
            sleep(1500);
        }
    }

    // ------------------------------------------------------------------ Log and progress

    private synchronized void addLog(String line) {
        log.addLast(line);
        logSeq++;
        while (log.size() > LOG_MAX) log.removeFirst();
    }

    @Override
    public void onLog(String line) {
        if (NOISE_LOG.matcher(line).find()) return;
        addLog(line);
        synchronized (this) {
            // While restoring, idevicerestore's output lines are the current "step"
            if ("running".equals(restore.optString("status")) && !line.startsWith("[")
                    && !line.startsWith("DEBUG")) {
                put(restore, "step", line);
            }
        }
    }

    @Override
    public synchronized void onProgress(int step, double progress) {
        if (!"running".equals(restore.optString("status"))) return;
        put(restore, "progress", Math.max(0, Math.min(1, progress)));
        if (step >= 0 && step < STEP_LABELS.length) put(restore, "step", STEP_LABELS[step]);
    }

    // ------------------------------------------------------------------ API used by the web UI

    String handle(String method, String path, String body) {
        try {
            Uri uri = Uri.parse("app://x" + path);
            JSONObject b = body == null || body.isEmpty() ? new JSONObject() : new JSONObject(body);
            switch (method + " " + uri.getPath()) {
                case "GET /api/state":
                    return state(parseLong(uri.getQueryParameter("since"))).toString();
                case "GET /api/firmwares":
                    return firmwares(uri.getQueryParameter("id")).toString();
                case "GET /api/ipsws":
                    return localIpsws().toString();
                case "POST /api/download":
                    startDownload(b.getString("url"), b.optString("sha1", null), b.optLong("size", 0));
                    break;
                case "POST /api/download/cancel":
                    cancelDownload = true;
                    break;
                case "POST /api/restore":
                    forceForTests = b.optBoolean("debug_force");
                    startRestore(b.getString("file"), b.optBoolean("erase"), b.optBoolean("dry_run"));
                    break;
                case "POST /api/ipsws/delete":
                    if (!safeIpsw(b.getString("file")).delete()) throw new IOException("Couldn't delete the file");
                    break;
                case "POST /api/log/clear":
                    synchronized (this) {
                        log.clear();
                    }
                    break;
                case "POST /api/usb/request":
                    synchronized (this) {
                        permissionAsked.clear();  // the monitor will ask again
                    }
                    break;
                default:
                    return error("Not found");
            }
            return "{\"ok\":true}";
        } catch (Exception e) {
            return error(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private static String error(String msg) {
        JSONObject o = new JSONObject();
        put(o, "error", msg);
        return o.toString();
    }

    private synchronized JSONObject state(long since) throws JSONException {
        JSONObject s = new JSONObject();
        s.put("device", device == null ? JSONObject.NULL : new JSONObject(device.toString()));
        s.put("device_error", JSONObject.NULL);
        s.put("download", download == null ? JSONObject.NULL : new JSONObject(download.toString()));
        s.put("restore", new JSONObject(restore.toString()));
        JSONArray usbArr = new JSONArray();
        for (Map.Entry<String, Boolean> e : usbDevices.entrySet()) {
            usbArr.put(new JSONObject().put("name", e.getKey()).put("permission", e.getValue()));
        }
        s.put("usb", usbArr);
        long first = logSeq - log.size();
        JSONArray lines = new JSONArray();
        long i = first;
        for (String l : log) {
            if (i++ >= since) lines.put(l);
        }
        s.put("log", lines);
        s.put("log_next", logSeq);
        return s;
    }

    private JSONObject firmwares(String id) throws Exception {
        if (id == null || !IDENTIFIER.matcher(id).matches()) throw new IllegalArgumentException("Invalid identifier");
        HttpURLConnection c = (HttpURLConnection) new URL(IPSW_API + id + "?type=ipsw").openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "dfu-mac-android");
        JSONObject data;
        try (InputStream in = c.getInputStream()) {
            data = new JSONObject(new String(readAll(in), "UTF-8"));
        }
        JSONArray out = new JSONArray();
        JSONArray fws = data.optJSONArray("firmwares");
        for (int i = 0; fws != null && i < fws.length(); i++) {
            JSONObject f = fws.getJSONObject(i);
            JSONObject o = new JSONObject();
            for (String k : new String[]{"version", "buildid", "url", "filesize", "sha1sum", "releasedate", "signed"}) {
                o.put(k, f.opt(k));
            }
            out.put(o);
        }
        return new JSONObject().put("name", data.optString("name")).put("identifier", id).put("firmwares", out);
    }

    private JSONObject localIpsws() throws JSONException {
        JSONArray files = new JSONArray();
        File[] list = ipswDir.listFiles();
        if (list != null) {
            Arrays.sort(list);
            for (File f : list) {
                if (f.getName().endsWith(".ipsw")) {
                    files.put(new JSONObject().put("file", f.getName()).put("size", f.length()));
                }
            }
        }
        StatFs st = new StatFs(ipswDir.getAbsolutePath());
        return new JSONObject().put("files", files).put("free", st.getAvailableBytes()).put("total", st.getTotalBytes());
    }

    private File safeIpsw(String name) throws IOException {
        File f = new File(ipswDir, new File(name).getName());
        if (!f.getName().endsWith(".ipsw") || !f.isFile()) throw new IOException("File not found");
        return f;
    }

    // ------------------------------------------------------------------ Download

    private void startDownload(String url, String sha1, long size) throws IOException {
        Uri u = Uri.parse(url);
        String host = u.getHost() == null ? "" : u.getHost();
        if (!"https".equals(u.getScheme()) || !(host.endsWith(".apple.com") || host.endsWith(".cdn-apple.com"))) {
            throw new IOException("Only downloads from Apple servers are allowed");
        }
        String name = new File(u.getPath()).getName();
        File part = new File(ipswDir, name + ".part");
        long have = part.exists() ? part.length() : 0;
        long free = new StatFs(ipswDir.getAbsolutePath()).getAvailableBytes();
        if (size > 0 && free < size - have) {
            throw new IOException("Not enough space: need " + fmt(size - have) + ", " + fmt(free) + " free");
        }
        synchronized (this) {
            if (downloadActive()) {
                throw new IOException("A download or import is already in progress");
            }
            download = new JSONObject();
            put(download, "file", name);
            put(download, "total", size);
            put(download, "done", have);
            put(download, "speed", 0);
            put(download, "status", "running");
            put(download, "error", JSONObject.NULL);
        }
        cancelDownload = false;
        EngineService.start(ctx);
        startThread("download", () -> downloadWorker(url, name, sha1));
    }

    private void downloadWorker(String url, String name, String sha1) {
        File fin = new File(ipswDir, name);
        File part = new File(ipswDir, name + ".part");
        wakeLock.acquire(12 * 60 * 60 * 1000L);
        try {
            MessageDigest h = MessageDigest.getInstance("SHA-1");
            long have = part.exists() ? part.length() : 0;
            if (have > 0) {
                setDl("status", "checking");  // re-hash what we already have so we can resume
                try (InputStream in = new FileInputStream(part)) {
                    byte[] buf = new byte[4 << 20];
                    int n;
                    while ((n = in.read(buf)) > 0) h.update(buf, 0, n);
                }
                setDl("status", "running");
            }
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", "dfu-mac-android");
            if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
            int code = c.getResponseCode();
            boolean append = have > 0 && code == 206;
            if (!append) {
                h.reset();
                have = 0;
            }
            long len = c.getContentLengthLong();
            if (len > 0) setDl("total", have + len);
            setDl("done", have);
            try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                byte[] buf = new byte[1 << 20];
                long done = have, t0 = System.nanoTime(), b0 = have;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelDownload) {
                        setDl("status", "cancelled");
                        return;
                    }
                    out.write(buf, 0, n);
                    h.update(buf, 0, n);
                    done += n;
                    long now = System.nanoTime();
                    if (now - t0 >= 1_000_000_000L) {
                        setDl("speed", (done - b0) * 1e9 / (now - t0));
                        t0 = now;
                        b0 = done;
                    }
                    setDl("done", done);
                }
            }
            if (sha1 != null && !sha1.isEmpty() && !hex(h.digest()).equalsIgnoreCase(sha1)) {
                part.delete();
                throw new IOException("SHA1 mismatch: the file is corrupt. Please download it again.");
            }
            if (!part.renameTo(fin)) throw new IOException("Couldn't rename the file");
            setDl("status", "done");
        } catch (Exception e) {
            synchronized (this) {
                put(download, "status", "error");
                put(download, "error", e.getMessage() != null ? e.getMessage() : e.toString());
            }
        } finally {
            wakeLock.release();
        }
    }

    // ------------------------------------------------------------------ Import an already-downloaded IPSW

    /**
     * Copies a user-picked .ipsw (Downloads, USB drive, cloud…) into the app's folder.
     * It's copied rather than used in place because idevicerestore needs a regular file path.
     */
    void importIpsw(Uri uri) {
        String name = null;
        long size = -1;
        try (android.database.Cursor c = ctx.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                name = c.getString(0);
                if (!c.isNull(1)) size = c.getLong(1);
            }
        } catch (RuntimeException e) {
            addLog("Couldn't read the file name: " + e);
        }
        if (name == null) name = "imported.ipsw";
        name = new File(name).getName();
        String fname = name;
        synchronized (this) {
            if (downloadActive()) {
                addLog("A download or import is already in progress");
                return;
            }
            download = new JSONObject();
            put(download, "file", fname);
            put(download, "total", size > 0 ? size : JSONObject.NULL);
            put(download, "done", 0);
            put(download, "speed", 0);
            put(download, "status", "copying");
            put(download, "error", JSONObject.NULL);
            if (!fname.toLowerCase(java.util.Locale.ROOT).endsWith(".ipsw")) {
                put(download, "status", "error");
                put(download, "error", "“" + fname + "” is not an .ipsw file");
                return;
            }
            long free = new StatFs(ipswDir.getAbsolutePath()).getAvailableBytes();
            if (size > 0 && free < size) {
                put(download, "status", "error");
                put(download, "error", "Not enough space: need " + fmt(size) + ", " + fmt(free) + " free");
                return;
            }
        }
        cancelDownload = false;
        EngineService.start(ctx);
        startThread("import", () -> {
            File part = new File(ipswDir, fname + ".part");
            wakeLock.acquire(2 * 60 * 60 * 1000L);
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(part)) {
                if (in == null) throw new IOException("Couldn't open the file");
                byte[] buf = new byte[4 << 20];
                long done = 0, t0 = System.nanoTime(), b0 = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelDownload) {
                        out.close();
                        part.delete();
                        setDl("status", "cancelled");
                        return;
                    }
                    out.write(buf, 0, n);
                    done += n;
                    long now = System.nanoTime();
                    if (now - t0 >= 1_000_000_000L) {
                        setDl("speed", (done - b0) * 1e9 / (now - t0));
                        t0 = now;
                        b0 = done;
                    }
                    setDl("done", done);
                }
                out.close();
                if (!part.renameTo(new File(ipswDir, fname))) throw new IOException("Couldn't rename the file");
                setDl("total", done);
                setDl("status", "imported");
                addLog("Imported " + fname + " (" + fmt(done) + ")");
            } catch (Exception e) {
                part.delete();
                synchronized (this) {
                    put(download, "status", "error");
                    put(download, "error", e.getMessage() != null ? e.getMessage() : e.toString());
                }
            } finally {
                wakeLock.release();
            }
        });
    }

    private synchronized void setDl(String k, Object v) {
        put(download, k, v);
    }

    // ------------------------------------------------------------------ Restore

    private volatile boolean forceForTests;

    private void startRestore(String fileName, boolean erase, boolean dryRun) throws IOException {
        File ipsw = safeIpsw(fileName);
        if (!dryRun) checkBattery();
        synchronized (this) {
            if ("running".equals(restore.optString("status"))) throw new IOException("A restore is already in progress");
            if (downloadActive()) throw new IOException("Wait for the download or import to finish");
            // Debug builds only: lets tests drive the engine without a Mac attached
            boolean debugForce = forceForTests
                    && (ctx.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
            if (device == null && !debugForce) throw new IOException("No Mac in DFU mode is connected");
            restore = idleRestore();
            put(restore, "status", "running");
            put(restore, "step", dryRun ? "Testing…" : "Starting…");
            put(restore, "file", ipsw.getName());
            put(restore, "erase", erase);
            put(restore, "dry_run", dryRun);
            put(restore, "started", System.currentTimeMillis() / 1000.0);
        }
        EngineService.start(ctx);
        startThread("restore", () -> {
            wakeLock.acquire(3 * 60 * 60 * 1000L);
            addLog("$ idevicerestore " + (erase ? "-e " : "") + (dryRun ? "-t " : "") + ipsw.getName());
            int code;
            try {
                code = Engine.nativeRestore(ipsw.getAbsolutePath(), cacheDir.getAbsolutePath(), erase, dryRun);
            } finally {
                wakeLock.release();
            }
            addLog("[idevicerestore exited with code " + code + "]");
            synchronized (this) {
                put(restore, "exit_code", code);
                if (code == 0) {
                    put(restore, "status", "done");
                    put(restore, "progress", 1.0);
                    put(restore, "step", dryRun
                            ? "Test passed: the Mac, the firmware and Apple's signature are all good."
                            : "Restore complete!");
                } else {
                    put(restore, "status", "error");
                    put(restore, "step", (dryRun ? "Test failed" : "Failed") + " (code " + code + "). Check the log.");
                }
            }
        });
    }

    /** The Mac may draw power from the phone over the cable; don't start on a low battery. */
    private void checkBattery() throws IOException {
        android.os.BatteryManager bm = (android.os.BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
        int level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
        if (level > 0 && level < 30 && !bm.isCharging()) {
            throw new IOException("Battery at " + level + "%. Charge it to at least 30% before starting.");
        }
    }

    private static JSONObject idleRestore() {
        JSONObject r = new JSONObject();
        put(r, "status", "idle");
        put(r, "progress", JSONObject.NULL);
        put(r, "step", JSONObject.NULL);
        put(r, "file", JSONObject.NULL);
        put(r, "erase", false);
        put(r, "dry_run", false);
        put(r, "exit_code", JSONObject.NULL);
        put(r, "started", JSONObject.NULL);
        return r;
    }

    // ------------------------------------------------------------------ Helpers

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void startThread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static long parseLong(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static String fmt(long n) {
        double v = n;
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        int i = 0;
        while (v >= 1024 && i < u.length - 1) {
            v /= 1024;
            i++;
        }
        return String.format(java.util.Locale.US, "%.1f %s", v, u[i]);
    }

    private void copyAsset(String asset, File dest) {
        try (InputStream in = ctx.getAssets().open(asset); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException e) {
            addLog("Couldn't copy " + asset + ": " + e);
        }
    }
}
