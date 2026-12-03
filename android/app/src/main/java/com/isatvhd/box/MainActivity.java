package com.isatvhd.box;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;

import org.json.JSONArray;
import org.json.JSONObject;


import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {

    LinearLayout root, channels;
    EditText serverField, userField, passField;
    TextView status;
    WebView video;
    HlsQueue queue;

    String server = "";
    String username = "";
    String password = "";
    String currentChannel = "";

    boolean playing = false;

    final AtomicBoolean readyHandled = new AtomicBoolean(false);

    int dp(float value) {
        return (int)(value * getResources().getDisplayMetrics().density + 0.5f);
    }

    TextView label(String text, int size) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(size);
        t.setPadding(dp(10), dp(8), dp(10), dp(8));
        return t;
    }

    EditText input(String hint, boolean secret) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(0xffaaaaaa);
        e.setPadding(dp(12), dp(5), dp(12), dp(5));
        e.setBackgroundColor(0xff263640);
        if (secret) e.setInputType(129);
        return e;
    }

    Button button(String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);

        buildUI();
        status.setText("Chrome video oynatıcısı hazır. Xtream bilgilerini gir.");
    }

    void buildUI() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff101820);
        root.setPadding(dp(10), dp(8), dp(10), dp(8));

        TextView title = label("isatvhd box", 24);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        serverField = input("Sunucu: http://adres:port", false);
        userField = input("Xtream kullanıcı adı", false);
        passField = input("Xtream şifre", true);

        root.addView(serverField);
        root.addView(userField);
        root.addView(passField);
        root.addView(button("XTREAM GİRİŞ", this::login));

        status = label("Sunucu bilgilerini girip giriş yap.", 14);
        root.addView(status);

        video = new WebView(this);
        video.setBackgroundColor(Color.BLACK);
        video.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings webSettings = video.getSettings();
        webSettings.setJavaScriptEnabled(true);
        webSettings.setDomStorageEnabled(true);
        webSettings.setMediaPlaybackRequiresUserGesture(false);
        webSettings.setLoadWithOverviewMode(true);
        webSettings.setUseWideViewPort(true);

        video.setWebChromeClient(new WebChromeClient());
        video.setWebViewClient(new WebViewClient());
        video.setVisibility(View.GONE);

        LinearLayout.LayoutParams videoParams =
            new LinearLayout.LayoutParams(-1, dp(230));
        root.addView(video, videoParams);

        root.addView(button("YAYINDAN ÇIK", this::stopPlayback));

        ScrollView scroll = new ScrollView(this);
        channels = new LinearLayout(this);
        channels.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(channels);

        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        setContentView(root);
    }

    String enc(String value) throws Exception {
        return URLEncoder.encode(
            value.replace('\u00A0', ' ').trim(),
            "UTF-8"
        );
    }

    String request(String address) throws Exception {
        String current = address.trim();
        Set<String> visited = new HashSet<>();

        while (true) {
            if (!visited.add(current)) {
                throw new IOException("HTTP yönlendirme döngüsü");
            }

            HttpURLConnection c =
                (HttpURLConnection)new URL(current).openConnection();

            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", "Mozilla/5.0 isatvhd-box");

            int code = c.getResponseCode();

            if (code == 301 || code == 302 || code == 303 ||
                code == 307 || code == 308) {

                String location = c.getHeaderField("Location");
                c.disconnect();

                if (location == null || location.trim().isEmpty()) {
                    throw new IOException("HTTP yönlendirme adresi bulunamadı");
                }

                current = new URL(
                    new URL(current), location.trim()
                ).toString();

                continue;
            }

            if (code < 200 || code >= 300) {
                c.disconnect();
                throw new IOException("HTTP " + code);
            }

            try (InputStream in = c.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {

                byte[] buffer = new byte[16384];
                int count;

                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                }

                return out.toString("UTF-8");

            } finally {
                c.disconnect();
            }
        }
    }

    void login() {
        server = serverField.getText().toString()
            .replace('\u00A0', ' ').trim();

        username = userField.getText().toString()
            .replace('\u00A0', ' ').trim();

        password = passField.getText().toString()
            .replace('\u00A0', ' ').trim();

        while (server.endsWith("/")) {
            server = server.substring(0, server.length() - 1);
        }

        if (server.isEmpty() || username.isEmpty() || password.isEmpty()) {
            status.setText("Sunucu, kullanıcı adı ve şifre gerekli.");
            return;
        }

        status.setText("Xtream bağlantısı kontrol ediliyor...");
        channels.removeAllViews();

        new Thread(() -> {
            try {
                String api = server + "/player_api.php?username=" +
                    enc(username) + "&password=" + enc(password) +
                    "&action=get_live_streams";

                JSONArray arr = new JSONArray(request(api));

                runOnUiThread(() -> {
                    channels.removeAllViews();
                    status.setText("Bağlandı. Kanal sayısı: " + arr.length());

                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item == null) continue;

                        String id = item.optString("stream_id", "");
                        String name = item.optString("name", "Kanal " + id);
                        String category = item.optString("category_name", "");

                        if (id.isEmpty()) continue;

                        Button b = button(
                            (category.isEmpty() ? "" : category + " • ") + name,
                            () -> playChannel(id, name)
                        );

                        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                        channels.addView(b);
                    }
                });

            } catch (Exception e) {
                runOnUiThread(() ->
                    status.setText("Xtream giriş hatası: " + e.getMessage())
                );
            }
        }).start();
    }

    void playChannel(String id, String name) {
        stopPlayback();

        try {
            String source = server + "/live/" +
                enc(username) + "/" + enc(password) + "/" + id + ".m3u8";

            currentChannel = name;
            playing = true;
            readyHandled.set(false);

            video.setVisibility(View.VISIBLE);
            video.setAlpha(1f);
            video.requestLayout();

            status.setText("HLS Queue başlatılıyor: " + name);

            File dir = new File(getCacheDir(), "hls-queue");

            queue = new HlsQueue(source, dir, new HlsQueue.Listener() {

                @Override
                public void ready(String localUrl) {
                    if (!readyHandled.compareAndSet(false, true)) return;

                    runOnUiThread(() -> playInChromePlayer(localUrl, name));
                }

                @Override
                public void message(String msg) {
                    runOnUiThread(() -> {
                        if (playing) status.setText(msg);
                    });
                }
            });

            queue.start();

        } catch (Exception e) {
            playing = false;
            status.setText("Yayın başlatılamadı: " + e.getMessage());
        }
    }



    void playInChromePlayer(String localUrl, String name) {
        if (!playing || video == null) return;

        try {
            video.setVisibility(View.VISIBLE);
            video.setAlpha(1f);

            video.getSettings().setJavaScriptEnabled(true);
            video.getSettings().setDomStorageEnabled(true);
            video.getSettings().setAllowFileAccess(true);
            video.getSettings().setMediaPlaybackRequiresUserGesture(false);

            String baseUrl = localUrl.substring(
                0, localUrl.lastIndexOf('/') + 1
            );

            String hlsLibrary;

            try (
                java.io.InputStream input =
                    getAssets().open("hls.min.js");
                java.io.ByteArrayOutputStream output =
                    new java.io.ByteArrayOutputStream()
            ) {
                byte[] buffer = new byte[65536];
                int count;

                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }

                hlsLibrary = new String(
                    output.toByteArray(),
                    "UTF-8"
                );
            }

            String safeUrl =
                org.json.JSONObject.quote(localUrl);

            StringBuilder html = new StringBuilder(
                hlsLibrary.length() + 12000
            );

            html.append("<!doctype html><html><head>");
            html.append("<meta charset='utf-8'>");
            html.append("<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no'>");

            html.append("<style>");
            html.append("*{box-sizing:border-box}");
            html.append("html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}");
            html.append("video{width:100%;height:100%;background:#000;object-fit:contain}");
            html.append("#info{position:absolute;z-index:10;top:12px;left:12px;right:12px;padding:10px;background:#202020dd;color:white;font:14px Arial;border-radius:5px}");
            html.append("</style>");

            html.append("<script>");
            html.append(hlsLibrary);
            html.append("</script>");

            html.append("</head><body>");
            html.append("<div id='info'>HLS oynatıcı hazırlanıyor...</div>");
            html.append("<video id='player' controls autoplay playsinline webkit-playsinline preload='auto'></video>");

            html.append("<script>");
            html.append("(function(){");

            html.append("const v=document.getElementById('player');");
            html.append("const info=document.getElementById('info');");
            html.append("const src=").append(safeUrl).append(";");
            html.append("let hls=null;");

            html.append("function msg(t){info.textContent=t;console.log('[ISATVHD_PLAYER] '+t);}");

            html.append("v.addEventListener('playing',function(){msg('Yayın oynatılıyor');setTimeout(function(){info.style.display='none';},2500);});");
            html.append("v.addEventListener('waiting',function(){msg('TS parçaları bekleniyor...');});");
            html.append("v.addEventListener('error',function(){msg('Video hatası: '+(v.error?v.error.code:'bilinmiyor'));});");

            html.append("if(window.Hls && Hls.isSupported()){");

            html.append("msg('HLS.js başlatılıyor...');");

            html.append("hls=new Hls({");
            html.append("enableWorker:true,");
            html.append("lowLatencyMode:false,");
            html.append("liveSyncDurationCount:1,");
            html.append("liveMaxLatencyDurationCount:4,");
            html.append("maxBufferLength:30,");
            html.append("maxMaxBufferLength:60,");
            html.append("backBufferLength:30,");
            html.append("manifestLoadingMaxRetry:10,");
            html.append("manifestLoadingRetryDelay:1000,");
            html.append("levelLoadingMaxRetry:10,");
            html.append("levelLoadingRetryDelay:1000,");
            html.append("fragLoadingMaxRetry:10,");
            html.append("fragLoadingRetryDelay:1000");
            html.append("});");

            html.append("hls.on(Hls.Events.MEDIA_ATTACHED,function(){msg('Yerel manifest yükleniyor...');hls.loadSource(src);});");

            html.append("hls.on(Hls.Events.MANIFEST_PARSED,function(){");
            html.append("msg('Manifest okundu, oynatma başlıyor...');");
            html.append("v.play().catch(function(e){msg('Oynatmak için ekrana dokunun');console.log(e);});");
            html.append("});");

            html.append("hls.on(Hls.Events.FRAG_LOADED,function(event,data){");
            html.append("msg('TS oynatıcıya ulaştı: '+data.frag.sn);");
            html.append("});");

            html.append("hls.on(Hls.Events.ERROR,function(event,data){");
            html.append("console.error('[ISATVHD_HLS_ERROR]',data.type,data.details,data);");
            html.append("msg('HLS hatası: '+data.details);");
            html.append("if(!data.fatal)return;");

            html.append("if(data.type===Hls.ErrorTypes.NETWORK_ERROR){");
            html.append("msg('Ağ hatası, yeniden deneniyor...');");
            html.append("hls.startLoad();");

            html.append("}else if(data.type===Hls.ErrorTypes.MEDIA_ERROR){");
            html.append("msg('Medya kurtarılıyor...');");
            html.append("hls.recoverMediaError();");

            html.append("}else{");
            html.append("msg('Oynatma durdu: '+data.details);");
            html.append("hls.destroy();");
            html.append("}");

            html.append("});");

            html.append("hls.attachMedia(v);");

            html.append("}else if(v.canPlayType('application/vnd.apple.mpegurl')){");
            html.append("msg('Yerel HLS oynatımı başlatılıyor...');");
            html.append("v.src=src;");
            html.append("v.play().catch(function(){msg('Oynatmak için ekrana dokunun');});");

            html.append("}else{");
            html.append("msg('WebView MediaSource/HLS desteği bulunamadı.');");
            html.append("}");

            html.append("window.addEventListener('beforeunload',function(){if(hls)hls.destroy();});");
            html.append("})();");
            html.append("</script></body></html>");

            status.setText("HLS.js oynatıcısı açılıyor: " + name);

            video.loadDataWithBaseURL(
                baseUrl,
                html.toString(),
                "text/html",
                "UTF-8",
                null
            );

        } catch (Exception e) {
            status.setText(
                "Video oynatıcı hatası: " + e.getMessage()
            );

            android.util.Log.e(
                "ISATVHD_VIDEO",
                "HLS PLAYER ERROR",
                e
            );
        }
    }

    void stopPlayback() {
        playing = false;
        readyHandled.set(false);

        if (video != null) {
            video.stopLoading();
            video.loadUrl("about:blank");
            video.setVisibility(View.GONE);
        }

        if (queue != null) {
            try {
                queue.stopAndClean();
            } catch (Exception ignored) {}
            queue = null;
        }

        if (status != null) {
            status.setText("Yayın kapatıldı.");
        }
    }

    @Override
    public void onBackPressed() {
        if (playing) {
            stopPlayback();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        stopPlayback();

        if (video != null) {
            video.stopLoading();
            video.destroy();
            video = null;
        }

        super.onDestroy();
    }
}
