package in.srm.openweb.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoView;
import org.mozilla.geckoview.StorageController;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebRequestError;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final String TAG = "OpenWebGecko";
    private static final String PREFS_NAME = "open_web_prefs";
    private static final String CACHE_FILE = "portal_cache.html";
    private static final String EXT_URI = "resource://android/assets/srm_ext/";
    private static final String EXT_ID = "srm-bridge@openweb.srm.in";
    private static final String NATIVE_APP = "srmBridge";

    private static final String LOGIN_URL =
            "https://sp.srmist.edu.in/srmiststudentportal/students/loginManager/youLogin.jsp";
    private static final String HOME_URL =
            "https://sp.srmist.edu.in/srmiststudentportal/students/template/HRDSystem.jsp";

    private static final long AUTO_SYNC_INTERVAL_MS = 10L * 60L * 1000L; // 10 minutes
    private static final long RESUME_MIN_GAP_MS = 60_000L;               // 1 minute
    private static final long STEP_TIMEOUT_MS = 15_000L;                 // 15 seconds

    private static final int[] FORM_IDS = new int[]{17, 9, 13, 10, 129, 24};
    private static final String[] SECTION_NAMES = new String[]{
            "Personal Details",
            "Attendance",
            "Internal Marks",
            "Timetable",
            "Academic Calendar",
            "Provisional Results"
    };
    private static final String[] READY_SELECTORS = new String[]{
            "#divMainDetails .card",
            "#divMainDetails table",
            "#divMainDetails table",
            "#divMainDetails table",
            "tr.ac-tr",
            "#divMainDetails .card"
    };

    private WebView uiWebView;
    private LinearLayout portalContainer;
    private TextView portalStatusLabel;
    private GeckoView geckoView;
    private GeckoRuntime geckoRuntime;
    private GeckoSession portalSession;
    private SharedPreferences prefs;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final StringBuilder htmlBundle = new StringBuilder();

    private volatile boolean isConnected = false;
    private volatile boolean isChecking = false;
    private volatile boolean isSyncing = false;
    private volatile String statusText = "Checking portal...";
    private volatile String lastSyncTime = "";
    private volatile String latestHtmlBundle = "";

    private boolean extensionReady = false;
    private boolean isPortalVisible = false;
    private boolean canPortalGoBack = false;
    private boolean syncWanted = false;
    private int syncStep = -1;
    private long lastCheckEpochMs = 0L;

    private final Runnable watchdogRunnable = () -> {
        if (isSyncing) {
            if (htmlBundle.length() > 100) {
                finishSync();
            } else {
                String stuckOn = (syncStep >= 0 && syncStep < SECTION_NAMES.length)
                        ? SECTION_NAMES[syncStep] : "portal";
                isSyncing = false;
                isChecking = false;
                syncWanted = false;
                syncStep = -1;
                statusText = "Sync timed out on " + stuckOn + " - tap dot to retry";
                if (isPortalVisible) {
                    showDashboardView();
                }
                notifyUiStatus();
                notifyUiToast(statusText, "error");
            }
        } else if (isChecking) {
            isChecking = false;
            syncWanted = false;
            syncStep = -1;
            isConnected = false;
            statusText = "Portal check timed out - tap red dot to sign in";
            notifyUiStatus();
        }
    };

    private final Runnable periodicSyncRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isDestroyed() && extensionReady && !isPortalVisible && !isSyncing && !isChecking) {
                triggerPortalCheckAndSync(false);
            }
            mainHandler.postDelayed(this, AUTO_SYNC_INTERVAL_MS);
        }
    };

    private final WebExtension.MessageDelegate bridgeDelegate = new WebExtension.MessageDelegate() {
        @Override
        public GeckoResult<Object> onMessage(String nativeApp, Object message, WebExtension.MessageSender sender) {
            if (!(message instanceof JSONObject)) {
                return null;
            }
            return handleExtensionMessage((JSONObject) message);
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        lastSyncTime = prefs.getString("last_sync_time", "");
        latestHtmlBundle = readCacheFile();

        uiWebView = findViewById(R.id.ui_webview);
        portalContainer = findViewById(R.id.portal_container);
        portalStatusLabel = findViewById(R.id.portal_status);
        geckoView = findViewById(R.id.geckoview);

        Button reloadBtn = findViewById(R.id.portal_reload_btn);
        Button backBtn = findViewById(R.id.portal_back_btn);

        reloadBtn.setOnClickListener(v -> {
            if (portalSession != null && !isSyncing) {
                portalStatusLabel.setText("Reloading SRM Portal...");
                portalSession.loadUri(LOGIN_URL);
            }
        });

        backBtn.setOnClickListener(v -> showDashboardView());

        setupUiWebView();
        setupGeckoPortal();

        mainHandler.postDelayed(periodicSyncRunnable, AUTO_SYNC_INTERVAL_MS);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupUiWebView() {
        uiWebView.setBackgroundColor(Color.parseColor("#05050d"));
        WebSettings ws = uiWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        uiWebView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        uiWebView.setWebChromeClient(new WebChromeClient());
        uiWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                notifyUiStatus();
            }
        });
        uiWebView.loadUrl("file:///android_asset/ui/index.html");
    }

    private void setupGeckoPortal() {
        geckoRuntime = GeckoRuntime.getDefault(this);
        portalSession = new GeckoSession();
        portalSession.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onCanGoBack(GeckoSession session, boolean canGoBack) {
                canPortalGoBack = canGoBack;
            }

            @Override
            public GeckoResult<String> onLoadError(GeckoSession session, String uri, WebRequestError error) {
                // Only fail the initial background check; ignore transient navigation errors mid-sync
                if (isChecking && !isSyncing) {
                    mainHandler.removeCallbacks(watchdogRunnable);
                    isChecking = false;
                    syncWanted = false;
                    syncStep = -1;
                    isConnected = false;
                    statusText = "Offline or portal unreachable";
                    notifyUiStatus();
                }
                return null;
            }
        });

        portalSession.open(geckoRuntime);
        portalSession.setActive(true);

        geckoRuntime.getWebExtensionController()
                .ensureBuiltIn(EXT_URI, EXT_ID)
                .accept(
                        extension -> {
                            if (extension != null) {
                                extension.setMessageDelegate(bridgeDelegate, NATIVE_APP);
                                portalSession.getWebExtensionController()
                                        .setMessageDelegate(extension, bridgeDelegate, NATIVE_APP);
                            }
                            extensionReady = true;
                            triggerPortalCheckAndSync(false);
                        },
                        e -> {
                            Log.e(TAG, "Failed to install SRM bridge extension", e);
                            statusText = "Portal bridge error - tap dot to open portal";
                            notifyUiStatus();
                        }
                );
    }

    private void showPortalView(boolean forceLoginUrl) {
        isPortalVisible = true;
        syncWanted = true;
        syncStep = -1;
        isSyncing = false;
        isChecking = false;
        mainHandler.removeCallbacks(watchdogRunnable);

        portalStatusLabel.setText("SRM Portal - Enter CAPTCHA & Login");
        uiWebView.setVisibility(View.GONE);
        portalContainer.setVisibility(View.VISIBLE);

        if (geckoView.getSession() != portalSession) {
            if (geckoView.getSession() != null) {
                geckoView.releaseSession();
            }
            geckoView.setSession(portalSession);
        }
        portalSession.setActive(true);

        if (forceLoginUrl) {
            portalSession.loadUri(LOGIN_URL);
        }
    }

    private void showDashboardView() {
        isPortalVisible = false;
        portalContainer.setVisibility(View.GONE);
        uiWebView.setVisibility(View.VISIBLE);
        if (geckoView.getSession() != null) {
            geckoView.releaseSession();
        }
        // Re-activate headless session on next tick after releaseSession completes
        mainHandler.post(() -> {
            if (portalSession != null && !isDestroyed()) {
                portalSession.setActive(true);
            }
        });
        notifyUiStatus();
    }

    private void triggerPortalCheckAndSync(boolean manual) {
        if (!extensionReady || portalSession == null) return;
        if (isPortalVisible) return;

        lastCheckEpochMs = System.currentTimeMillis();
        isChecking = true;
        isSyncing = false;
        syncWanted = true;
        syncStep = -1;
        htmlBundle.setLength(0);
        statusText = manual ? "Checking portal & syncing..." : "Checking portal session...";
        notifyUiStatus();

        resetWatchdog();
        portalSession.setActive(true);
        portalSession.loadUri(HOME_URL);
    }

    private void resetWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable);
        mainHandler.postDelayed(watchdogRunnable, STEP_TIMEOUT_MS);
    }

    private GeckoResult<Object> handleExtensionMessage(JSONObject msg) {
        String type = msg.optString("type", "");
        JSONObject reply = new JSONObject();

        try {
            if ("LOGIN_PAGE".equals(type)) {
                mainHandler.removeCallbacks(watchdogRunnable);
                isConnected = false;
                isChecking = false;
                isSyncing = false;
                syncStep = -1;
                statusText = "Portal logged out - tap red dot to sign in";
                notifyUiStatus();

                if (isPortalVisible) {
                    portalStatusLabel.setText("SRM Portal - Enter CAPTCHA & Login");
                    String savedUser = prefs.getString("saved_user", "");
                    String savedPass = prefs.getString("saved_pass", "");
                    if (!savedUser.isEmpty() || !savedPass.isEmpty()) {
                        reply.put("action", "AUTOFILL");
                        reply.put("username", savedUser);
                        reply.put("password", savedPass);
                    } else {
                        reply.put("action", "NONE");
                    }
                } else {
                    syncWanted = false;
                    reply.put("action", "NONE");
                }
                return GeckoResult.fromValue(reply);
            }

            if ("LOGGED_IN".equals(type)) {
                isConnected = true;
                isChecking = false;
                String incomingHtml = msg.optString("html", "");

                if (syncWanted && syncStep == -1) {
                    // Stay on visible GeckoView until all 6 tabs finish so GeckoView never stalls
                    isSyncing = true;
                    syncStep = 0;
                    htmlBundle.setLength(0);
                    if (!incomingHtml.isEmpty()) {
                        htmlBundle.append("\n").append(incomingHtml);
                    }
                    statusText = "Syncing " + SECTION_NAMES[0] + " (1/" + FORM_IDS.length + ")...";
                    if (isPortalVisible) {
                        portalStatusLabel.setText(statusText);
                    }
                    notifyUiStatus();
                    resetWatchdog();

                    reply.put("action", "NAVIGATE_FORM");
                    reply.put("formId", FORM_IDS[0]);
                    reply.put("readySelector", READY_SELECTORS[0]);
                    return GeckoResult.fromValue(reply);
                }

                if (isSyncing && syncStep >= 0 && syncStep < FORM_IDS.length) {
                    if (!incomingHtml.isEmpty()) {
                        htmlBundle.append("\n").append(incomingHtml);
                    }
                    syncStep++;
                    if (syncStep < FORM_IDS.length) {
                        statusText = "Syncing " + SECTION_NAMES[syncStep] + " (" + (syncStep + 1) + "/" + FORM_IDS.length + ")...";
                        if (isPortalVisible) {
                            portalStatusLabel.setText(statusText);
                        }
                        notifyUiStatus();
                        resetWatchdog();

                        reply.put("action", "NAVIGATE_FORM");
                        reply.put("formId", FORM_IDS[syncStep]);
                        reply.put("readySelector", READY_SELECTORS[syncStep]);
                        return GeckoResult.fromValue(reply);
                    } else {
                        finishSync();
                        reply.put("action", "DONE");
                        return GeckoResult.fromValue(reply);
                    }
                }

                statusText = "Connected to SRM Portal";
                notifyUiStatus();
                reply.put("action", "NONE");
                return GeckoResult.fromValue(reply);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error handling extension message", e);
        }

        return GeckoResult.fromValue(reply);
    }

    private void finishSync() {
        mainHandler.removeCallbacks(watchdogRunnable);
        isSyncing = false;
        isChecking = false;
        syncWanted = false;
        syncStep = -1;
        isConnected = true;

        String bundle = htmlBundle.toString();
        if (!bundle.trim().isEmpty()) {
            latestHtmlBundle = bundle;
            writeCacheFile(bundle);
            lastSyncTime = new SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(new Date());
            prefs.edit().putString("last_sync_time", lastSyncTime).apply();
        }
        statusText = "Synced " + lastSyncTime;

        if (isPortalVisible) {
            showDashboardView();
        }
        notifyUiSyncComplete();
    }

    private void notifyUiStatus() {
        runOnUiThread(() -> {
            if (uiWebView != null) {
                uiWebView.evaluateJavascript(
                        "if(window.onNativeStatusUpdate){window.onNativeStatusUpdate();}",
                        null
                );
            }
        });
    }

    private void notifyUiSyncComplete() {
        runOnUiThread(() -> {
            if (uiWebView != null) {
                uiWebView.evaluateJavascript(
                        "if(window.onNativeSyncComplete){window.onNativeSyncComplete();}",
                        null
                );
            }
        });
    }

    private void notifyUiToast(String msg, String type) {
        runOnUiThread(() -> {
            if (uiWebView != null) {
                uiWebView.evaluateJavascript(
                        "if(typeof showToast==='function'){showToast(" + JSONObject.quote(msg) + "," + JSONObject.quote(type) + ");}",
                        null
                );
            }
        });
    }

    private void writeCacheFile(String text) {
        try {
            File f = new File(getFilesDir(), CACHE_FILE);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.e(TAG, "Cache write failed", e);
        }
    }

    private String readCacheFile() {
        try {
            File f = new File(getFilesDir(), CACHE_FILE);
            if (!f.exists()) return "";
            byte[] data = new byte[(int) f.length()];
            try (FileInputStream fis = new FileInputStream(f)) {
                int read = fis.read(data);
                if (read > 0) return new String(data, 0, read, StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            Log.e(TAG, "Cache read failed", e);
        }
        return "";
    }

    @Override
    protected void onResume() {
        super.onResume();
        long now = System.currentTimeMillis();
        if (extensionReady && !isPortalVisible && !isSyncing && !isChecking
                && (now - lastCheckEpochMs > RESUME_MIN_GAP_MS)) {
            triggerPortalCheckAndSync(false);
        }
    }

    @Override
    public void onBackPressed() {
        if (isPortalVisible) {
            if (canPortalGoBack && portalSession != null && !isSyncing) {
                portalSession.goBack();
            } else {
                showDashboardView();
            }
            return;
        }
        uiWebView.evaluateJavascript(
                "(function(){ if(typeof currentTab!=='undefined' && currentTab!=='dashboard'){ navigate('dashboard'); return 'NAV'; } return 'EXIT'; })()",
                res -> {
                    if (res != null && res.contains("EXIT")) {
                        super.onBackPressed();
                    }
                }
        );
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (geckoView != null && geckoView.getSession() != null) {
            geckoView.releaseSession();
        }
        if (portalSession != null) {
            portalSession.close();
            portalSession = null;
        }
        super.onDestroy();
    }

    public class AndroidBridge {

        @JavascriptInterface
        public void openPortal() {
            runOnUiThread(() -> showPortalView(!isConnected));
        }

        @JavascriptInterface
        public void openPortalLogin() {
            runOnUiThread(() -> showPortalView(true));
        }

        @JavascriptInterface
        public void syncNow() {
            runOnUiThread(() -> triggerPortalCheckAndSync(true));
        }

        @JavascriptInterface
        public String getStatus() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("connected", isConnected);
                obj.put("checking", isChecking);
                obj.put("syncing", isSyncing);
                obj.put("statusText", statusText);
                obj.put("lastSync", lastSyncTime);
            } catch (Exception ignored) {}
            return obj.toString();
        }

        @JavascriptInterface
        public String getLatestHtmlBundle() {
            return latestHtmlBundle != null ? latestHtmlBundle : "";
        }

        @JavascriptInterface
        public void saveCredentials(String username, String password) {
            prefs.edit()
                    .putString("saved_user", username != null ? username.trim() : "")
                    .putString("saved_pass", password != null ? password : "")
                    .apply();
        }

        @JavascriptInterface
        public String getSavedNetId() {
            return prefs.getString("saved_user", "");
        }

        @JavascriptInterface
        public void logout() {
            runOnUiThread(() -> {
                mainHandler.removeCallbacks(watchdogRunnable);
                isConnected = false;
                isChecking = false;
                isSyncing = false;
                syncWanted = false;
                syncStep = -1;
                latestHtmlBundle = "";
                lastSyncTime = "";
                statusText = "Logged out - tap red dot to sign in";

                prefs.edit().clear().apply();
                File f = new File(getFilesDir(), CACHE_FILE);
                if (f.exists()) f.delete();

                if (geckoRuntime != null) {
                    geckoRuntime.getStorageController().clearData(StorageController.ClearFlags.COOKIES);
                }
                notifyUiStatus();
            });
        }
    }
}