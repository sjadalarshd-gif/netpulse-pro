package com.netpulse.pro;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Base64;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String VIRTUAL_HOST = "netpulse.local";
    private static final String PREFS_NAME = "netpulse_prefs";
    private static final int REQ_IMPORT_JSON = 2001;
    private static final int REQ_CREATE_DOCUMENT = 2002;
    private static final int REQ_LOCATION_PERM = 2003;

    private WebView webView;
    private SpeedDbHelper db;
    private NetworkInspector inspector;
    private SpeedTestEngine speedEngine;
    private LiveMonitorManager liveMonitor;
    private SharedPreferences prefs;

    private byte[] pendingSaveBytes;
    private String pendingSaveName;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        window.setStatusBarColor(Color.parseColor("#070D1A"));
        window.setNavigationBarColor(Color.parseColor("#0A1224"));

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        db = new SpeedDbHelper(this);
        inspector = new NetworkInspector(this);
        speedEngine = new SpeedTestEngine(db, inspector);

        SpeedTestEngine.Listener sharedTestListener = new SpeedTestEngine.Listener() {
            @Override
            public void onProgress(JSONObject payload) {
                emitToJs("test_progress", payload.toString());
            }

            @Override
            public void onComplete(JSONObject record) {
                emitToJs("test_complete", record.toString());
            }

            @Override
            public void onError(String message) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("message", message);
                    emitToJs("test_error", o.toString());
                } catch (Exception ignored) {}
            }

            @Override
            public void onCancelled() {
                emitToJs("test_cancelled", "{}");
            }
        };

        liveMonitor = new LiveMonitorManager(
            db,
            inspector,
            speedEngine,
            new LiveMonitorManager.TickListener() {
                @Override
                public void onLiveTick(JSONObject tick) {
                    emitToJs("live_tick", tick.toString());
                }

                @Override
                public void onAutoTestTriggered() {
                    emitToJs("auto_test_started", "{}");
                }
            },
            sharedTestListener
        );

        // Restore saved continuous monitor preferences
        boolean logEnabled = prefs.getBoolean("continuousLogEnabled", true);
        int logInterval = prefs.getInt("logIntervalSec", 15);
        int autoMin = prefs.getInt("autoTestMinutes", 0);
        String autoMode = prefs.getString("autoTestMode", "quick");
        boolean probePing = prefs.getBoolean("probePingInMonitor", false);
        liveMonitor.configure(logEnabled, logInterval, autoMin, autoMode, probePing);

        if (prefs.getBoolean("keepScreenOn", false)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        webView = new WebView(this);
        webView.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));
        webView.setBackgroundColor(Color.parseColor("#070D1A"));
        webView.setHorizontalScrollBarEnabled(false);
        webView.setVerticalScrollBarEnabled(true);
        webView.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(false);
        settings.setUseWideViewPort(true);
        settings.setTextZoom(100);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);

        webView.addJavascriptInterface(new NetPulseBridge(sharedTestListener), "NetPulseNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && VIRTUAL_HOST.equalsIgnoreCase(uri.getHost())) {
                    return serveLocalAsset(uri.getPath());
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return url == null || !url.contains(VIRTUAL_HOST);
            }
        });

        webView.setWebChromeClient(new WebChromeClient());
        webView.loadUrl("https://" + VIRTUAL_HOST + "/index.html");

        liveMonitor.start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (liveMonitor != null) liveMonitor.start();
    }

    @Override
    protected void onDestroy() {
        if (liveMonitor != null) liveMonitor.stop();
        if (speedEngine != null) speedEngine.cancel();
        if (db != null) db.close();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (webView != null) {
            webView.evaluateJavascript(
                "(function(){ return window.handleAndroidBack ? window.handleAndroidBack() : false; })()",
                new android.webkit.ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (!"true".equals(value)) {
                            MainActivity.super.onBackPressed();
                        }
                    }
                }
            );
        } else {
            super.onBackPressed();
        }
    }

    private void emitToJs(final String eventType, final String jsonPayload) {
        if (webView == null) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView == null) return;
                String safeJson = jsonPayload == null ? "{}" : jsonPayload;
                String js = "if(window.onNetPulseEvent){window.onNetPulseEvent(" +
                    JSONObject.quote(eventType) + "," + safeJson + ");}";
                webView.evaluateJavascript(js, null);
            }
        });
    }

    private WebResourceResponse serveLocalAsset(String path) {
        try {
            String assetPath = (path == null || path.equals("/") || path.isEmpty())
                ? "index.html"
                : (path.startsWith("/") ? path.substring(1) : path);
            InputStream is = getAssets().open(assetPath);
            String mime = guessMimeType(assetPath);
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "no-store");
            return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, is);
        } catch (Exception e) {
            return null;
        }
    }

    private String guessMimeType(String path) {
        String lower = path.toLowerCase(Locale.US);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    private void saveExportBytes(final String filename, final String mimeType, final byte[] bytes) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String safeName = filename.replaceAll("[\\\\/:*?\"<>|]", "_");
                if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        ContentValues values = new ContentValues();
                        values.put("_display_name", safeName);
                        values.put("mime_type", mimeType);
                        values.put("relative_path", Environment.DIRECTORY_DOWNLOADS + "/NetPulsePro");
                        ContentResolver cr = getContentResolver();
                        Uri downloadsUri = Uri.parse("content://media/external/downloads");
                        Uri itemUri = cr.insert(downloadsUri, values);
                        if (itemUri != null) {
                            OutputStream os = cr.openOutputStream(itemUri);
                            if (os != null) {
                                os.write(bytes);
                                os.flush();
                                os.close();
                                showToast("تم الحفظ في Downloads/NetPulsePro: " + safeName);
                                return;
                            }
                        }
                    } catch (Exception ignored) {}
                } else {
                    try {
                        File dir = new File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                            "NetPulsePro"
                        );
                        if (!dir.exists()) dir.mkdirs();
                        File out = new File(dir, safeName);
                        FileOutputStream fos = new FileOutputStream(out);
                        fos.write(bytes);
                        fos.flush();
                        fos.close();
                        showToast("تم الحفظ في Downloads/NetPulsePro: " + safeName);
                        return;
                    } catch (Exception ignored) {}
                }

                // Fallback to SAF Save As dialog
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        pendingSaveBytes = bytes;
                        pendingSaveName = safeName;
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType(mimeType);
                        intent.putExtra(Intent.EXTRA_TITLE, safeName);
                        try {
                            startActivityForResult(intent, REQ_CREATE_DOCUMENT);
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "تعذر فتح نافذة الحفظ", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        }).start();
    }

    private void showToast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CREATE_DOCUMENT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingSaveBytes != null) {
                try {
                    OutputStream os = getContentResolver().openOutputStream(data.getData());
                    if (os != null) {
                        os.write(pendingSaveBytes);
                        os.flush();
                        os.close();
                        Toast.makeText(this, "تم حفظ الملف بنجاح: " + pendingSaveName, Toast.LENGTH_LONG).show();
                    }
                } catch (Exception e) {
                    Toast.makeText(this, "فشل حفظ الملف: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
            pendingSaveBytes = null;
            pendingSaveName = null;
        } else if (requestCode == REQ_IMPORT_JSON) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final Uri uri = data.getData();
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            InputStream is = getContentResolver().openInputStream(uri);
                            if (is == null) return;
                            BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                            StringBuilder sb = new StringBuilder();
                            String line;
                            while ((line = br.readLine()) != null) sb.append(line).append('\n');
                            br.close();
                            int count = db.importJson(sb.toString());
                            JSONObject ev = new JSONObject();
                            ev.put("imported", count);
                            emitToJs("import_complete", ev.toString());
                            showToast("تم استيراد " + count + " سجل جديد بنجاح");
                        } catch (Exception e) {
                            showToast("تعذر قراءة ملف النسخة الاحتياطية");
                        }
                    }
                }).start();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION_PERM) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    JSONObject info = inspector.inspect(false);
                    emitToJs("network_info", info.toString());
                }
            }).start();
        }
    }

    private class NetPulseBridge {
        private final SpeedTestEngine.Listener listener;

        NetPulseBridge(SpeedTestEngine.Listener listener) {
            this.listener = listener;
        }

        @JavascriptInterface
        public boolean startSpeedTest(String mode) {
            return speedEngine.start(mode, "quick".equalsIgnoreCase(mode) ? "quick" : "full", listener);
        }

        @JavascriptInterface
        public void cancelSpeedTest() {
            speedEngine.cancel();
        }

        @JavascriptInterface
        public void requestNetworkInfo(final boolean fetchPublicMeta) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    if (fetchPublicMeta) inspector.invalidatePublicCache();
                    JSONObject info = inspector.inspect(fetchPublicMeta);
                    emitToJs("network_info", info.toString());
                }
            }).start();
        }

        @JavascriptInterface
        public void runPingTool(final String host, final int probes) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    JSONObject res = inspector.pingHost(host, probes);
                    emitToJs("ping_result", res.toString());
                }
            }).start();
        }

        @JavascriptInterface
        public String getHistory(int rangeHours, String connFilter, String typeFilter) {
            return db.getRecordsJson(rangeHours, connFilter, typeFilter, 500);
        }

        @JavascriptInterface
        public String getStats(int rangeHours, String connFilter) {
            return db.getStatsJson(rangeHours, connFilter);
        }

        @JavascriptInterface
        public String getLiveTimeline(int rangeMinutes) {
            return db.getLiveTimelineJson(rangeMinutes);
        }

        @JavascriptInterface
        public boolean deleteRecord(long id) {
            return db.deleteRecord(id);
        }

        @JavascriptInterface
        public boolean updateNote(long id, String note) {
            return db.updateNote(id, note);
        }

        @JavascriptInterface
        public void clearHistory() {
            db.clearAllRecords();
            db.clearTimeline();
            showToast("تم مسح السجل التاريخي المحلي");
        }

        @JavascriptInterface
        public void configureMonitor(boolean logEnabled, int logIntervalSec, int autoTestMinutes, String autoTestMode, boolean probePing) {
            liveMonitor.configure(logEnabled, logIntervalSec, autoTestMinutes, autoTestMode, probePing);
            prefs.edit()
                .putBoolean("continuousLogEnabled", logEnabled)
                .putInt("logIntervalSec", logIntervalSec)
                .putInt("autoTestMinutes", autoTestMinutes)
                .putString("autoTestMode", autoTestMode)
                .putBoolean("probePingInMonitor", probePing)
                .apply();
        }

        @JavascriptInterface
        public void resetSessionStats() {
            liveMonitor.resetSessionCounters();
        }

        @JavascriptInterface
        public String getMonitorState() {
            JSONObject state = liveMonitor.getStateJson();
            try {
                state.put("keepScreenOn", prefs.getBoolean("keepScreenOn", false));
            } catch (Exception ignored) {}
            return state.toString();
        }

        @JavascriptInterface
        public void setKeepScreenOn(final boolean enabled) {
            prefs.edit().putBoolean("keepScreenOn", enabled).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (enabled) {
                        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    } else {
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    }
                }
            });
        }

        @JavascriptInterface
        public void setThemeColors(final String statusHex, final String navHex) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        getWindow().setStatusBarColor(Color.parseColor(statusHex));
                        getWindow().setNavigationBarColor(Color.parseColor(navHex));
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void exportCsv() {
            String csv = db.exportCsv();
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            try {
                saveExportBytes("NetPulse_History_" + stamp + ".csv", "text/csv", csv.getBytes("UTF-8"));
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void exportJson() {
            String json = db.exportAllJson();
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            try {
                saveExportBytes("NetPulse_Backup_" + stamp + ".json", "application/json", json.getBytes("UTF-8"));
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void importJsonFile() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    try {
                        startActivityForResult(Intent.createChooser(intent, "اختر ملف النسخة الاحتياطية JSON"), REQ_IMPORT_JSON);
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "تعذر فتح منتقي الملفات", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        @JavascriptInterface
        public void saveFile(String filename, String mimeType, String base64Data) {
            try {
                byte[] bytes = Base64.decode(base64Data, Base64.DEFAULT);
                saveExportBytes(filename, mimeType, bytes);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void requestLocationPermission() {
            if (Build.VERSION.SDK_INT >= 23) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION_PERM);
                        } else {
                            requestNetworkInfo(false);
                        }
                    }
                });
            }
        }
    }
}
