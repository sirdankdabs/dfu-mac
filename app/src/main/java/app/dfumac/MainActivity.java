package app.dfumac;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;

public class MainActivity extends Activity {
    private WebView web;
    private Core core;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable keepAwake = new Runnable() {
        @Override
        public void run() {
            // 只有下载/恢复进行时才常亮，避免空闲时也一直亮屏耗电
            if (core != null && core.isBusy()) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            ui.postDelayed(this, 2000);
        }
    };

    /** 暴露给 Web UI 的桥接，即 window.DFU。 */
    public static final class Bridge {
        private final MainActivity activity;

        Bridge(MainActivity activity) {
            this.activity = activity;
        }

        @JavascriptInterface
        public String call(String method, String path, String body) {
            return activity.core.handle(method, path, body);
        }

        /** 打开系统文件选择器，导入在应用之外下载的 .ipsw。 */
        @JavascriptInterface
        public void pickIpsw() {
            activity.runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*");
                activity.startActivityForResult(i, REQ_PICK_IPSW);
            });
        }

        @JavascriptInterface
        public void shareText(String text) {
            activity.runOnUiThread(() -> activity.shareText(text));
        }
    }

    private static final int REQ_PICK_IPSW = 2;

    /** 打开 Android 分享面板并带上给定文本（用于分享日志）。 */
    void shareText(String text) {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(send, getString(R.string.share_log)));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_IPSW && resultCode == RESULT_OK && data != null && data.getData() != null) {
            core.importIpsw(data.getData());
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        core = Core.get(this);
        EngineService.start(this);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setBackgroundColor(getColor(R.color.bg));
        web.addJavascriptInterface(new Bridge(this), "DFU");
        // 页面里的外链（例如仓库地址）必须交给系统浏览器：一旦 WebView 导航到远程页面，
        // window.DFU 仍然可用，那个页面就能调用删除固件、开始恢复等操作。
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri.toString().startsWith("file:///android_asset/")) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException ignored) {
                    // 没有可处理该链接的应用时安静忽略
                }
                return true;
            }
        });
        ui.post(keepAwake);
        // 如果没有 WebChromeClient，WebView 会静默丢弃 alert()/confirm()，
        // confirm() 会返回 false，导致“开始”按钮点了没有反应。
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton(getString(R.string.ok), (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.confirm())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton(getString(R.string.ok), (d, w) -> result.confirm())
                        .setNegativeButton(getString(R.string.cancel), (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }
        });
        // Android 15+ 采用边到边（edge-to-edge）绘制：为容器设置内边距，让内容避开系统栏
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(getColor(R.color.bg));
        root.addView(web);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        // Android 13+ 走预测性返回回调；更早版本仍走 onBackPressed
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        web.loadUrl("file:///android_asset/index.html");
    }

    /** 返回键：优先回退网页历史；恢复进行中则退到后台，而不是关闭应用。 */
    private void handleBack() {
        if (web.canGoBack()) {
            web.goBack();
        } else if (core.isBusy()) {
            moveTaskToBack(true);  // 绝不在恢复进行中关闭应用
        } else {
            finish();
        }
    }

    // Android 13+ 已在 onCreate 注册 OnBackInvokedCallback；这里只服务更早的系统
    @SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        handleBack();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(keepAwake);
        if (isFinishing() && !core.isBusy()) EngineService.stop(this);
        web.destroy();
        super.onDestroy();
    }
}
