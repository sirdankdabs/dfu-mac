package app.dfumac;

import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** 固件列表查询（ipsw.me）与本机 IPSW 文件管理。 */
final class FirmwareApi {
    private static final String IPSW_API = "https://api.ipsw.me/v4/device/";
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z]+\\d+,\\d+");
    private static final String[] FIRMWARE_KEYS =
            {"version", "buildid", "url", "filesize", "sha1sum", "releasedate", "signed"};
    private static final long CACHE_MS = 10 * 60 * 1000L;
    private static final long ERROR_CACHE_MS = 15000L;

    private final File ipswDir;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Set<String> fetching = ConcurrentHashMap.newKeySet();

    private static final class Cached {
        final JSONObject json;
        final long at;

        Cached(JSONObject json, long at) {
            this.json = json;
            this.at = at;
        }
    }

    FirmwareApi(File ipswDir) {
        this.ipswDir = ipswDir;
    }

    /**
     * 不阻塞 Web UI：命中缓存立即返回，否则启动后台查询并先返回 {"pending":true}，
     * 界面稍后再取一次。原来同步查询最长会卡住 JS 线程两分钟。
     */
    JSONObject firmwares(String id) throws JSONException {
        if (id == null || !IDENTIFIER.matcher(id).matches()) throw new IllegalArgumentException("无效的标识符");
        Cached c = cache.get(id);
        if (c != null) {
            long ttl = c.json.has("error") ? ERROR_CACHE_MS : CACHE_MS;
            if (System.currentTimeMillis() - c.at < ttl) return c.json;
        }
        if (fetching.add(id)) {
            Util.startThread("firmware-" + id, () -> {
                JSONObject out = null;
                try {
                    out = fetch(id);
                } catch (Exception e) {
                    JSONObject err = new JSONObject();
                    try {
                        err.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                        err.put("identifier", id);
                    } catch (JSONException ignored) {
                    }
                    out = err;
                } finally {
                    fetching.remove(id);
                }
                cache.put(id, new Cached(out, System.currentTimeMillis()));
            });
        }
        return new JSONObject().put("pending", true).put("identifier", id);
    }

    /** 查询某机型 Apple 仍在签名的固件（失败重试 3 次，递增退避）。 */
    private JSONObject fetch(String id) throws Exception {
        JSONObject data = null;
        Exception last = null;
        for (int attempt = 1; attempt <= 3 && data == null; attempt++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(IPSW_API + id + "?type=ipsw").openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                c.setRequestProperty("User-Agent", "dfu-mac-android");
                try (InputStream in = c.getInputStream()) {
                    data = new JSONObject(new String(Util.readAll(in), "UTF-8"));
                }
            } catch (Exception e) {
                last = e;
                if (attempt < 3) {
                    try {
                        Thread.sleep(1500L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new Exception("固件列表查询已中断");
                    }
                }
            }
        }
        if (data == null) throw new Exception("无法获取固件列表（已重试 3 次）："
                + (last != null && last.getMessage() != null ? last.getMessage() : String.valueOf(last))
                + "。请检查手机网络后重试，或在电脑上自行下载 IPSW 后通过“导入已下载的 IPSW”使用。");
        JSONArray out = new JSONArray();
        JSONArray fws = data.optJSONArray("firmwares");
        for (int i = 0; fws != null && i < fws.length(); i++) {
            JSONObject f = fws.getJSONObject(i);
            JSONObject o = new JSONObject();
            for (String k : FIRMWARE_KEYS) {
                Util.put(o, k, f.opt(k));
            }
            out.put(o);
        }
        return new JSONObject().put("name", data.optString("name")).put("identifier", id).put("firmwares", out);
    }

    /** 本机已下载的 IPSW 及磁盘剩余空间。 */
    JSONObject localIpsws() throws JSONException {
        JSONArray files = new JSONArray();
        File[] list = ipswDir.listFiles();
        if (list != null) {
            Arrays.sort(list);
            for (File f : list) {
                if (isIpsw(f.getName())) {
                    files.put(new JSONObject().put("file", f.getName()).put("size", f.length()));
                }
            }
        }
        StatFs st = new StatFs(ipswDir.getAbsolutePath());
        return new JSONObject()
                .put("files", files)
                .put("free", st.getAvailableBytes())
                .put("total", st.getTotalBytes());
    }

    /** 把用户传来的文件名解析为 ipsw 目录下的真实文件，拒绝目录穿越与非 .ipsw。 */
    File resolve(String name) throws IOException {
        File f = new File(ipswDir, new File(name).getName());
        if (!isIpsw(f.getName()) || !f.isFile()) throw new IOException("文件不存在");
        return f;
    }

    /** 扩展名大小写不敏感：从浏览器下载的文件常常是 .IPSW。 */
    private static boolean isIpsw(String name) {
        return name != null && name.toLowerCase(Locale.US).endsWith(".ipsw");
    }
}
