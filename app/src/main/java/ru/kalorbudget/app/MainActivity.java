package ru.kalorbudget.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Главный экран: интерфейс приложения — локальная страница assets/www/index.html.
 * Под ней лежит второй, невидимый WebView, через который PriceFetcher собирает цены с сайтов магазинов.
 */
public class MainActivity extends Activity {
    private static final int REQ_STORE = 41;
    private static final String START_URL = "file:///android_asset/www/index.html";

    private WebView ui;
    private PriceFetcher fetcher;
    private String pickingStore = "";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout root = new FrameLayout(this);
        WebView worker = new WebView(this);
        root.addView(worker, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ui = new WebView(this);
        root.addView(ui, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        ui.setBackgroundColor(night ? 0xFF111412 : 0xFFF4F1EA);

        WebSettings s = ui.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        ui.setWebChromeClient(new WebChromeClient());
        ui.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if ("file".equals(u.getScheme())) return false;
                openExternal(u.toString());
                return true;
            }
        });

        fetcher = new PriceFetcher(worker, this::sendToUi);
        ui.addJavascriptInterface(new AppBridge(), "AndroidApp");
        ui.loadUrl(START_URL);
    }

    /** Передаёт JSON-сообщение в интерфейс: window.__nativeMsg("...") */
    private void sendToUi(String json) {
        runOnUiThread(() -> ui.evaluateJavascript(
                "window.__nativeMsg&&window.__nativeMsg(" + JSONObject.quote(json) + ")", null));
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, getString(R.string.no_app), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onBackPressed() {
        ui.evaluateJavascript("(window.handleBack&&window.handleBack())?'1':'0'", v -> {
            if (v == null || !v.contains("1")) finish();
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_STORE) return;
        CookieManager.getInstance().flush();
        try {
            JSONObject o = new JSONObject();
            o.put("type", "storePicked");
            o.put("store", pickingStore);
            sendToUi(o.toString());
        } catch (JSONException ignored) {
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onDestroy() {
        if (fetcher != null) fetcher.cancel(false);
        super.onDestroy();
    }

    /** Методы, доступные странице как window.AndroidApp.* */
    public class AppBridge {
        @JavascriptInterface
        public String info() {
            String version = "0";
            try {
                version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception ignored) {
            }
            try {
                return new JSONObject().put("native", true).put("version", version).toString();
            } catch (JSONException e) {
                return "{\"native\":true}";
            }
        }

        @JavascriptInterface
        public void updatePrices(String job) {
            runOnUiThread(() -> fetcher.start(job));
        }

        @JavascriptInterface
        public void cancelUpdate() {
            runOnUiThread(() -> fetcher.cancel(true));
        }

        @JavascriptInterface
        public void openStore(String store, String url) {
            runOnUiThread(() -> {
                if (url == null || !url.startsWith("https://")) return;
                pickingStore = store == null ? "" : store;
                Intent i = new Intent(MainActivity.this, StoreBrowserActivity.class);
                i.putExtra(StoreBrowserActivity.EXTRA_URL, url);
                startActivityForResult(i, REQ_STORE);
            });
        }

        @JavascriptInterface
        public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text));
                Toast.makeText(MainActivity.this, getString(R.string.copied), Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface
        public void share(String text) {
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                try {
                    startActivity(Intent.createChooser(send, getString(R.string.share)));
                } catch (ActivityNotFoundException ignored) {
                }
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            runOnUiThread(() -> openExternal(url));
        }
    }
}
