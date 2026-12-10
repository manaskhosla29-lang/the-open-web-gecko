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
import org.mozilla.geckoview.GeckoRuntimeSettings;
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
    private static final String NATIVE_APP = "srmBridge";

    private static final String LOGIN_URL =
            "https://sp.srmist.edu.in/srmiststudentportal/students/loginManager/youLogin.jsp";
    private static final String KEEP_ALIVE_URL =
            "https://sp.srmist.edu.in/srmiststudentportal/students/loginManager/UserHomePage.jsp";

    private static final long AUTO_SYNC_INTERVAL_MS = 10L * 60L * 1000L; // 10 minutes
    private static final long RESUME_MIN_GAP_MS = 60_000L;               // 1 minute
    private static final long STEP_TIMEOUT_MS = 18_000L;                 // 18 seconds per section

    private static final int[] FORM_IDS = new int[]{17, 9, 13, 10, 129, 24, 126};
    private static final String[] SECTION_NAMES = new String[]{
            "Personal Details",
            "Attendance Details",
            "Internal Mark Details",
            "Timetable",
            "Academic Calendar",
            "Provisional Results",
            "Exam Time Table"
    };

    private static GeckoRuntime sGeckoRuntime = null;

    private WebView uiWebView;
    private LinearLayout portalContainer;
    private TextView portalStatusLabel;
    private GeckoView geckoView;
    private GeckoRuntime geckoRuntime;
    private GeckoSession portalSession;
    private SharedPreferences prefs;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final StringBuilder htmlBundle = new StringBuilder();
    private final StringBuilder debugLog = new StringBuilder();

    private volatile boolean isConnected = false;
    private volatile boolean isChecking = false;
    private volatile boolean isSyncing = false;
    private volatile String statusText = "Checking portal...";
    private volatile String lastSyncTime = "";
    private volatile String latestHtmlBundle = "";
    private volatile String latestDebugLog = "";

    private WebExtension.Port activePort = null;
    private boolean extensionReady = false;
    private boolean isPortalVisible = false;
    private boolean canPortalGoBack = false;
    private boolean syncWanted = false;
    private boolean awaitingCapture = false;
    private int syncStep = -1;
    private int capturedSections = 0;
    private long lastCheckEpochMs = 0L;

    private void addLog(String line) {
        Log.d(TAG, line);
        debugLog.append(line).append("\n");
        if (debugLog.length() > 3500) {
            debugLog.delete(0, debugLog.length() - 3500);
        }
        latestDebugLog = debugLog.toString();
    }

    private final Runnable watchdogRunnable = () -> {
        if (isSyncing) {
            addLog("WATCHDOG step=" + syncStep + " port=" + (activePort != null));
            if (activePort != null && syncStep >= 0 && syncStep + 1 < FORM_IDS.length) {
                syncStep++;
                sendNavigateCommand(activePort, syncStep);
                return;
            }
            if (capturedSections > 0 && htmlBundle.length() > 100) {
                finishSync();
            } else {
                isChecking = false;
                isSyncing = false;
                syncWanted = false;
                awaitingCapture = false;
                syncStep = -1;
                statusText = isConnected
                        ? "Sync timed out - tap Live to retry"
                        : "Portal check timed out - tap dot to sign in";
                if (isPortalVisible) {
                    showDashboardView();
                } else {
                    notifyUiStatus();
                }
            }
        } else if (isChecking) {
            addLog("WATCHDOG initial check timed out");
            isChecking = false;
            syncWanted = false;
            awaitingCapture = false;
            syncStep = -1;
            isConnected = false;
            statusText = "Portal check timed out - tap dot to sign in";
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

    private final WebExtension.PortDelegate portDelegate = new WebExtension.PortDelegate() {
        @Override
        public void onPortMessage(Object message, WebExtension.Port port) {
            if (message instanceof JSONObject) {
                handlePortMessage((JSONObject) message, port);
            }
        }

        @Override
        public void onDisconnect(WebExtension.Port port) {
            if (activePort == port) {
                activePort = null;
            }
        }
    };

    private final WebExtension.MessageDelegate bridgeDelegate = new WebExtension.MessageDelegate() {
        @Override
        public void onConnect(WebExtension.Port port) {
            activePort = port;
            port.setDelegate(portDelegate);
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
            if (portalSession != null) {
                portalContainer.setVisibility(View.VISIBLE);
                ensureSessionAttached();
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

    private void ensureSessionAttached() {
        if (geckoView != null && portalSession != null && geckoView.getSession() != portalSession) {
            geckoView.setSession(portalSession);
        }
        if (portalSession != null) {
            portalSession.setActive(true);
        }
    }

    private void setupGeckoPortal() {
        if (sGeckoRuntime == null) {
            File profileDir = new File(getFilesDir(), "gecko_profile");
            if (!profileDir.exists()) {
                profileDir.mkdirs();
            }
            GeckoRuntimeSettings runtimeSettings = new GeckoRuntimeSettings.Builder()
                    .arguments(new String[]{"--profile", profileDir.getAbsolutePath()})
                    .build();
            sGeckoRuntime = GeckoRuntime.create(getApplicationContext(), runtimeSettings);
        }
        geckoRuntime = sGeckoRuntime;

        portalSession = new GeckoSession();
        portalSession.setNavigationDelegate(new GeckoSession.NavigationDelegate() {
            @Override
            public void onCanGoBack(GeckoSession session, boolean canGoBack) {
                canPortalGoBack = canGoBack;
            }

            @Override
            public GeckoResult<String> onLoadError(GeckoSession session, String uri, WebRequestError error) {
                addLog("LOAD_ERROR uri=" + uri + " code=" + error.code);
                if (isChecking || isSyncing) {
                    mainHandler.removeCallbacks(watchdogRunnable);
                    isChecking = false;
                    isSyncing = false;
                    syncWanted = false;
                    awaitingCapture = false;
                    syncStep = -1;
                    isConnected = false;
                    statusText = "Offline or portal unreachable";
                    if (isPortalVisible) {
                        showDashboardView();
                    } else {
                        notifyUiStatus();
                    }
                }
                return null;
            }
        });

        portalSession.open(geckoRuntime);
        // Keep portalSession permanently attached to geckoView (never releaseSession during runtime)
        geckoView.setSession(portalSession);
        portalSession.setActive(true);

        geckoRuntime.getWebExtensionController()
                .installBuiltIn(EXT_URI)
                .accept(
                        extension -> {
                            if (extension != null) {
                                extension.setMessageDelegate(bridgeDelegate, NATIVE_APP);
                                portalSession.getWebExtensionController()
                                        .setMessageDelegate(extension, bridgeDelegate, NATIVE_APP);
                            }
                            extensionReady = true;
                            addLog("EXT installed OK");
                            triggerPortalCheckAndSync(false);
                        },
                        e -> {
                            addLog("EXT install failed: " + e);
                            statusText = "Portal bridge error - tap dot to open portal";
                            notifyUiStatus();
                        }
                );
    }

    private void showPortalView(boolean forceLoginUrl, boolean autoSyncAfterLogin) {
        isPortalVisible = true;
        syncWanted = autoSyncAfterLogin;
        syncStep = -1;
        awaitingCapture = false;
        isSyncing = false;
        isChecking = false;
        capturedSections = 0;
        mainHandler.removeCallbacks(watchdogRunnable);

        portalStatusLabel.setText(forceLoginUrl ? "SRM Portal - Enter CAPTCHA & Login" : "SRM Student Portal");
        // Always make portalContainer VISIBLE and attach session BEFORE loadUri(LOGIN_URL)
        uiWebView.setVisibility(View.GONE);
        portalContainer.setVisibility(View.VISIBLE);
        ensureSessionAttached();

        if (forceLoginUrl && portalSession != null) {
            portalSession.loadUri(LOGIN_URL);
        }
    }

    private void showDashboardView() {
        isPortalVisible = false;
        // Keep portalSession permanently attached; use INVISIBLE so GeckoView keeps compositing during background sync
        portalContainer.setVisibility(View.INVISIBLE);
        uiWebView.setVisibility(View.VISIBLE);
        ensureSessionAttached();
        notifyUiStatus();
    }

    private void triggerPortalCheckAndSync(boolean manual) {
        if (!extensionReady || portalSession == null) return;
        if (isPortalVisible) return;

        lastCheckEpochMs = System.currentTimeMillis();
        isChecking = true;
        isSyncing = false;
        syncWanted = true;
        awaitingCapture = false;
        syncStep = -1;
        capturedSections = 0;
        htmlBundle.setLength(0);
        debugLog.setLength(0);
        addLog("CHECK start manual=" + manual);
        statusText = manual ? "Syncing portal in background..." : "Checking portal session...";
        notifyUiStatus();

        resetWatchdog();
        ensureSessionAttached();
        portalSession.loadUri(KEEP_ALIVE_URL);
    }

    private void resetWatchdog() {
        mainHandler.removeCallbacks(watchdogRunnable);
        mainHandler.postDelayed(watchdogRunnable, STEP_TIMEOUT_MS);
    }

    private void sendNavigateCommand(WebExtension.Port port, int step) {
        awaitingCapture = true;
        statusText = "Syncing " + SECTION_NAMES[step] + " (" + (step + 1) + "/" + FORM_IDS.length + ")...";
        if (isPortalVisible) {
            portalStatusLabel.setText(statusText);
        }
        notifyUiStatus();
        resetWatchdog();

        try {
            JSONObject cmd = new JSONObject();
            cmd.put("action", "NAVIGATE_FORM");
            cmd.put("formId", FORM_IDS[step]);
            cmd.put("step", step);
            port.postMessage(cmd);
        } catch (Exception e) {
            addLog("SEND_NAV error: " + e);
        }
    }

    private void sendCaptureCommand(WebExtension.Port port, int step) {
        statusText = "Reading " + SECTION_NAMES[step] + " (" + (step + 1) + "/" + FORM_IDS.length + ")...";
        if (isPortalVisible) {
            portalStatusLabel.setText(statusText);
        }
        notifyUiStatus();
        resetWatchdog();

        try {
            JSONObject cmd = new JSONObject();
            cmd.put("action", "CAPTURE_SECTION");
            cmd.put("step", step);
            port.postMessage(cmd);
        } catch (Exception e) {
            addLog("SEND_CAP error: " + e);
        }
    }

    private void sendAutofillIfSaved(WebExtension.Port port) {
        String savedUser = prefs.getString("saved_user", "");
        String savedPass = prefs.getString("saved_pass", "");
        if (savedUser.isEmpty() && savedPass.isEmpty()) return;
        try {
            JSONObject cmd = new JSONObject();
            cmd.put("action", "AUTOFILL");
            cmd.put("username", savedUser);
            cmd.put("password", savedPass);
            port.postMessage(cmd);
        } catch (Exception e) {
            addLog("AUTOFILL error: " + e);
        }
    }

    private void handlePortMessage(JSONObject msg, WebExtension.Port port) {
        String type = msg.optString("type", "");

        if ("PAGE_LOADED".equals(type)) {
            String state = msg.optString("state", "");
            String url = msg.optString("url", "");

            if ("LOGIN".equals(state)) {
                mainHandler.removeCallbacks(watchdogRunnable);
                addLog("PAGE_LOADED LOGIN url=" + url);
                isConnected = false;
                isChecking = false;
                isSyncing = false;
                awaitingCapture = false;
                syncStep = -1;
                statusText = "Portal logged out - tap red dot to sign in";
                if (isPortalVisible) {
                    portalStatusLabel.setText("SRM Portal - Enter CAPTCHA & Login");
                    sendAutofillIfSaved(port);
                } else {
                    syncWanted = false;
                }
                notifyUiStatus();
                return;
            }

            if ("PORTAL".equals(state)) {
                isConnected = true;
                isChecking = false;

                if (isSyncing && awaitingCapture && syncStep >= 0 && syncStep < FORM_IDS.length) {
                    addLog("RELOADED for step=" + syncStep + " url=" + url);
                    sendCaptureCommand(port, syncStep);
                    return;
                }

                if (syncWanted && !isSyncing) {
                    debugLog.setLength(0);
                    addLog("PORTAL url=" + url + " hasMain=" + msg.optBoolean("hasMain") + " links=" + msg.optInt("linkCount"));
                    String fnSrc = msg.optString("fnSrc", "");
                    if (!fnSrc.isEmpty()) addLog("fn=" + fnSrc);

                    isSyncing = true;
                    syncStep = 0;
                    capturedSections = 0;
                    htmlBundle.setLength(0);

                    // Redirect immediately to the Dashboard while 7-tab sync runs in background GeckoView
                    if (isPortalVisible) {
                        showDashboardView();
                    }

                    sendNavigateCommand(port, 0);
                    return;
                }

                statusText = "Connected to SRM Portal";
                notifyUiStatus();
            }
            return;
        }

        if ("SECTION_DATA".equals(type)) {
            int step = msg.optInt("step", -1);
            if (!isSyncing || step != syncStep) {
                return;
            }
            awaitingCapture = false;

            String sectionHtml = msg.optString("html", "");
            String note = msg.optString("note", "");
            String preview = msg.optString("preview", "");
            addLog("S" + step + "(" + FORM_IDS[step] + "): chars=" + sectionHtml.length() + " " + note);
            if (!msg.optBoolean("matched", false) && !preview.isEmpty()) {
                addLog("  txt=" + preview);
            }

            if (!sectionHtml.trim().isEmpty()) {
                htmlBundle.append("\n").append(sectionHtml);
                capturedSections++;
            }

            syncStep++;
            if (syncStep < FORM_IDS.length) {
                sendNavigateCommand(port, syncStep);
            } else {
                finishSync();
            }
        }
    }

    private void finishSync() {
        mainHandler.removeCallbacks(watchdogRunnable);
        isSyncing = false;
        isChecking = false;
        syncWanted = false;
        awaitingCapture = false;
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
        ensureSessionAttached();
        long now = System.currentTimeMillis();
        if (extensionReady && !isPortalVisible && !isSyncing && !isChecking
                && (now - lastCheckEpochMs > RESUME_MIN_GAP_MS)) {
            triggerPortalCheckAndSync(false);
        }
    }

    @Override
    public void onBackPressed() {
        if (isPortalVisible) {
            if (canPortalGoBack && portalSession != null) {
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
            runOnUiThread(() -> showPortalView(!isConnected, !isConnected));
        }

        @JavascriptInterface
        public void openPortalLogin() {
            runOnUiThread(() -> showPortalView(true, true));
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
        public String getDebugLog() {
            return latestDebugLog != null ? latestDebugLog : "";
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
                awaitingCapture = false;
                syncStep = -1;
                capturedSections = 0;
                latestHtmlBundle = "";
                lastSyncTime = "";
                debugLog.setLength(0);
                latestDebugLog = "";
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