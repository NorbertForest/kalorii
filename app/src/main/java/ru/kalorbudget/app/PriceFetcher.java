package ru.kalorbudget.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Невидимый браузер для сбора цен.
 * Задание приходит из интерфейса: список магазинов, у каждого — адрес сайта и скрипт поиска.
 * Для каждого магазина: открыть сайт как обычный браузер, подождать, пока он загрузится и сам
 * сходит в своё API (отсюда берутся служебные заголовки x-*), затем выполнить скрипт поиска
 * внутри страницы магазина. Скрипт присылает результаты через window.PriceBridge.post(json),
 * а они пересылаются в интерфейс.
 */
public final class PriceFetcher {
    public interface Sink {
        void send(String json);
    }

    private final WebView web;
    private final Context ctx;
    private final Sink sink;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, String> sniffed = new ConcurrentHashMap<>();
    private volatile String[] sniffPrefixes = new String[0];

    private JSONArray stores;
    private JSONObject current;
    private int index = -1;
    private int injections;
    private boolean running;
    private boolean gotMessage;

    private final Runnable injectTask = this::inject;
    private final Runnable idleTask = this::onIdle;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    public PriceFetcher(WebView web, Sink sink) {
        this.web = web;
        this.ctx = web.getContext();
        this.sink = sink;

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadsImagesAutomatically(false);
        s.setMediaPlaybackRequiresUserGesture(true);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        web.addJavascriptInterface(new Bridge(), "PriceBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                // Ничего не подменяем, только запоминаем служебные заголовки, с которыми сайт ходит в своё API.
                String url = request.getUrl().toString();
                for (String prefix : sniffPrefixes) {
                    if (prefix.isEmpty() || !url.startsWith(prefix)) continue;
                    Map<String, String> headers = request.getRequestHeaders();
                    if (headers != null) {
                        for (Map.Entry<String, String> e : headers.entrySet()) {
                            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
                            if (k.startsWith("x-") && !k.equals("x-requested-with") && e.getValue() != null) {
                                sniffed.put(k, e.getValue());
                            }
                        }
                    }
                    break;
                }
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                return !("https".equals(scheme) || "http".equals(scheme));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!running || current == null || url == null || url.startsWith("about:")) return;
                emit("page", "url", url);
                // Сайт мог сначала показать проверку и перезагрузиться — тогда запускаем скрипт ещё раз.
                if (injections == 0 || (!gotMessage && injections < 2)) {
                    main.removeCallbacks(injectTask);
                    main.postDelayed(injectTask, current.optLong("settleMs", 4500));
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (running && request.isForMainFrame()) {
                    emit("native-log", "t", ctx.getString(R.string.load_error, String.valueOf(error.getDescription())));
                }
            }
        });
    }

    public void start(String jobJson) {
        cancel(false);
        try {
            stores = new JSONObject(jobJson).getJSONArray("stores");
        } catch (JSONException e) {
            emit("native-log", "t", ctx.getString(R.string.bad_job, String.valueOf(e.getMessage())));
            emitType("all-done", null);
            return;
        }
        running = true;
        index = -1;
        next();
    }

    public void cancel(boolean notify) {
        boolean was = running;
        running = false;
        main.removeCallbacks(injectTask);
        main.removeCallbacks(idleTask);
        sniffPrefixes = new String[0];
        if (was) {
            web.stopLoading();
            web.loadUrl("about:blank");
            if (notify) emitType("cancelled", null);
        }
        current = null;
    }

    private void next() {
        main.removeCallbacks(injectTask);
        main.removeCallbacks(idleTask);
        if (!running) return;
        index++;
        if (stores == null || index >= stores.length()) {
            running = false;
            current = null;
            sniffPrefixes = new String[0];
            web.loadUrl("about:blank");
            emitType("all-done", null);
            return;
        }
        current = stores.optJSONObject(index);
        if (current == null) {
            next();
            return;
        }
        injections = 0;
        gotMessage = false;
        sniffed.clear();
        sniffPrefixes = current.optString("sniff", "").split("\\|");
        emitType("store-start", current.optString("id"));
        main.postDelayed(idleTask, current.optLong("idleMs", 35000) + current.optLong("settleMs", 4500));
        web.loadUrl(current.optString("url", "about:blank"));
    }

    private void inject() {
        if (!running || current == null) return;
        injections++;
        String cookies = CookieManager.getInstance().getCookie(current.optString("url"));
        JSONObject nat = new JSONObject();
        try {
            nat.put("headers", new JSONObject(new HashMap<>(sniffed)));
            nat.put("cookies", cookies == null ? "" : cookies);
        } catch (JSONException ignored) {
        }
        emit("native-log", "t", ctx.getString(R.string.fetch_start, injections));
        web.evaluateJavascript("window.__NATIVE=" + nat + ";" + current.optString("script"), null);
    }

    private void onIdle() {
        if (!running || current == null) return;
        emitType("timeout", current.optString("id"));
        web.stopLoading();
        next();
    }

    private void onScriptMessage(String json) {
        if (!running || current == null) return;
        try {
            JSONObject o = new JSONObject(json);
            if (!current.optString("id").equals(o.optString("store"))) return;
            gotMessage = true;
            main.removeCallbacks(idleTask);
            main.postDelayed(idleTask, current.optLong("idleMs", 35000));
            sink.send(json);
            if ("done".equals(o.optString("type"))) next();
        } catch (JSONException ignored) {
        }
    }

    private void emitType(String type, String store) {
        try {
            JSONObject o = new JSONObject().put("type", type);
            if (store != null) o.put("store", store);
            sink.send(o.toString());
        } catch (JSONException ignored) {
        }
    }

    private void emit(String type, String key, String value) {
        try {
            JSONObject o = new JSONObject().put("type", type).put(key, value);
            if (current != null) o.put("store", current.optString("id"));
            sink.send(o.toString());
        } catch (JSONException ignored) {
        }
    }

    /** window.PriceBridge внутри страницы магазина. Вызывается из фонового потока WebView. */
    public final class Bridge {
        @JavascriptInterface
        public void post(String json) {
            if (json == null || json.length() > 300000) return;
            main.post(() -> onScriptMessage(json));
        }
    }
}
