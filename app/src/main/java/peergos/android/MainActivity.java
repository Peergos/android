package peergos.android;

import peergos.android.sync.PeergosAccount;
import peergos.android.sync.SyncPermission;

import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.app.PendingIntent;
import android.app.ProgressDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.provider.DocumentsContract;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Environment;
import android.os.PowerManager;
import android.content.ContentValues;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.content.SharedPreferences;
import android.provider.MediaStore;
import android.provider.Settings;
import android.os.storage.StorageManager;
import android.util.Size;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.autofill.AutofillManager;
import android.webkit.DownloadListener;
import android.webkit.MimeTypeMap;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.appcompat.app.AlertDialog;

import com.yubico.yubikit.android.YubiKitManager;
import com.yubico.yubikit.android.transport.nfc.NfcConfiguration;
import com.yubico.yubikit.android.transport.nfc.NfcNotAvailable;
import com.yubico.yubikit.android.transport.usb.UsbConfiguration;
import com.yubico.yubikit.android.transport.usb.DeviceFilter;
import com.yubico.yubikit.android.transport.usb.UsbYubiKeyDevice;
import com.yubico.yubikit.core.YubiKeyDevice;
import com.yubico.yubikit.core.fido.FidoConnection;
import com.yubico.yubikit.core.smartcard.SmartCardConnection;
import com.yubico.yubikit.fido.Cbor;
import com.yubico.yubikit.fido.ctap.Ctap2Session;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import android.widget.AbsoluteLayout;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.splashscreen.SplashScreen;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.documentfile.provider.DocumentFile;
import androidx.lifecycle.ProcessLifecycleOwner;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import com.webauthn4j.data.client.Origin;

import org.peergos.util.Futures;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import peergos.server.Builder;
import peergos.server.DirectOnlyStorage;
import peergos.server.JdbcPkiCache;
import peergos.server.Main;
import peergos.server.SyncProperties;
import peergos.server.UserService;
import peergos.server.net.LocalApiAuth;
import peergos.server.corenode.JdbcIpnsAndSocial;
import peergos.server.login.ConfigDeviceTokenStore;
import peergos.server.login.JdbcAccount;
import peergos.server.mutable.JdbcPointerCache;
import peergos.server.net.OnlinePoster;
import peergos.server.net.SyncConfigHandler;
import peergos.server.sql.SqlSupplier;
import peergos.server.storage.FileBlockCache;
import peergos.server.storage.LocalAppStorage;
import peergos.server.storage.OfflinePinner;
import peergos.server.storage.PinnedBlockCache;
import peergos.server.storage.RememberedServerInfo;
import peergos.server.storage.auth.JdbcBatCave;
import peergos.server.sync.PairLogger;
import peergos.server.sync.SyncConfig;
import peergos.server.sync.SyncRunner;
import peergos.server.sync.SyncStatus;
import peergos.server.util.Args;
import peergos.server.util.Logging;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.OnlineState;
import peergos.shared.corenode.CoreNode;
import peergos.shared.corenode.OfflineCorenode;
import peergos.shared.crypto.hash.Hasher;
import peergos.shared.io.ipfs.api.JSONParser;
import peergos.shared.login.OfflineAccountStore;
import peergos.shared.mutable.HttpMutablePointers;
import peergos.shared.mutable.MutablePointersProxy;
import peergos.shared.mutable.OfflinePointerCache;
import peergos.shared.social.HttpSocialNetwork;
import peergos.shared.social.SocialNetworkProxy;
import peergos.shared.storage.ContentAddressedStorage;
import peergos.shared.storage.HttpSpaceUsage;
import peergos.shared.storage.SpaceUsageProxy;
import peergos.shared.storage.UnauthedCachingStorage;
import peergos.shared.storage.auth.BatCave;
import peergos.shared.storage.auth.HttpBatCave;
import peergos.shared.storage.auth.OfflineBatCache;
import peergos.shared.storage.controller.HttpInstanceAdmin;
import peergos.server.storage.LocalVersionInstanceAdmin;
import peergos.shared.user.Account;
import peergos.shared.user.EntryPoint;
import peergos.shared.user.HttpAccount;
import peergos.shared.user.HttpPoster;
import peergos.shared.user.ServerMessager;
import peergos.shared.user.fs.AbsoluteCapability;
import peergos.shared.user.fs.FileWrapper;
import peergos.shared.user.fs.Thumbnail;
import peergos.shared.user.fs.ThumbnailGenerator;
import peergos.shared.util.Constants;
import peergos.shared.util.Either;

public class MainActivity extends AppCompatActivity {

    public static final int PORT = 7777;
    /** Opens one calendar entry, from a reminder: its UID, if it has reached Peergos yet, and
     *  the start of the occurrence in ms. */
    public static final String EXTRA_ENTRY_ID = "entryId";
    public static final String EXTRA_ENTRY_AT = "entryAt";
    /** Set once the page has been asked for, after which a link reaches it as a fragment change. */
    private boolean pageRequested = false;
    /** whether the page was asked for with the activity's intent, kept over a recreation */
    private static final String STATE_PAGE_REQUESTED = "pageRequested";
    /** Set once the page has drawn something, or could not: the splash comes down then. */
    private volatile boolean firstPageShown = false;
    public static final long MAX_BLOCK_CACHE_SIZE = 500 * 1024 * 1024L;
    public static final String SYNC_CHANNEL_ID = "sync-progress";
    public static final int SYNC_NOTIFICATION_ID = 77;
    public static final int SYNC_NOTIFICATION_ERROR_ID = 78;

    /** A tap on one of the app's notifications brings the app back, as its icon does */
    static PendingIntent openApp(Context context) {
        Intent open = new Intent(context, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                // the running activity, which serves the page, rather than a second one
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE);
    }
    WebView webView, cardDetails;
    View fullscreenView;
    WebChromeClient.CustomViewCallback fullscreenCallback;
    // From targetSdk 36 predictive back is on and onBackPressed is never called, so back
    // closed the app. Disabled when there is nowhere to go back to, so the system exits.
    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(false) {
        @Override
        public void handleOnBackPressed() {
            if (fullscreenView != null) {
                WebChromeClient.CustomViewCallback callback = fullscreenCallback;
                exitFullscreen();
                callback.onCustomViewHidden();
            } else if (cardDetails != null) {
                closeCardDetails();
            } else if (webView.canGoBack()) {
                webView.goBack();
            }
            updateBackCallback();
        }
    };

    void exitFullscreen() {
        if (fullscreenView == null)
            return;
        ((FrameLayout) getWindow().getDecorView()).removeView(fullscreenView);
        fullscreenView = null;
        fullscreenCallback = null;
        new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView())
                .show(WindowInsetsCompat.Type.systemBars());
        updateBackCallback();
    }

    void updateBackCallback() {
        backCallback.setEnabled(fullscreenView != null || cardDetails != null || (webView != null && webView.canGoBack()));
    }
    YubiKitManager yubiKitManager;
    AlertDialog fido2Dialog;
    volatile int pendingCallbackId = -1;
    interface Fido2Op { void run(Ctap2Session ctap2) throws Exception; }
    volatile Fido2Op pendingOp = null;
    // The server the app is pinned to: security keys only ever sign for it, whatever the page
    // asks for, and its pages, like payment, are the only foreign ones the main frame shows
    static volatile String serverHost = null;
    static volatile String serverScheme = null;
    static volatile String webauthnOrigin = null;
    // set once this process's server is up: a server we didn't start, listening on our port, has none
    static volatile LocalApiAuth localAuth = null;
    Crypto crypto;
    HttpPoster poster;
    ContentAddressedStorage localDht;
    CoreNode core;
    ActivityResultLauncher requestPermissions;
    private ActivityResultLauncher<String[]> localNetworkRequest;
    /** The answer to the local network permission, which starting the server waits for. Shared by the activities
     *  of this process, as one may be recreated while the question is on screen. */
    private static volatile CompletableFuture<Boolean> localNetworkAnswer;
    private static volatile boolean localNetworkAsking = false;
    private static volatile boolean localNetworkRefusalShown = false;
    // requested on the http server thread, completed on the ui thread, by whichever activity the picker's answer
    // comes back to: the one that asked may have been recreated meanwhile
    static volatile CompletableFuture<String> chosenHostDir;
    // The activity in front. The server outlives activities - a theme or language change, split screen, recreates
    // this one under it - so it asks this rather than the one it was started from, which is gone.
    private static volatile MainActivity current;
    // a dialog can only go up while this activity is on screen
    private volatile boolean resumed = false;
    // the calendar and contacts are only started when the user asks for them, so that is when
    // their permissions are worth asking for rather than on launch
    private final Runnable calendarPermissionAsker = () -> queuePermissions(true, false, false);
    private volatile boolean askedForCalendar = false;
    private final Runnable contactsPermissionAsker = () -> queuePermissions(false, true, false);
    private volatile boolean askedForContacts = false;
    // Android drops a request made while another is on screen, so everything wanted at about the same time - the
    // calendar and contacts turned on together, or either at start with notifications - goes in one request
    private volatile boolean calendarWanted, contactsWanted, notificationsWanted;
    private static final long PERMISSION_GATHER_MS = 300;
    private final Handler permissionAsker = new Handler(Looper.getMainLooper());
    private final Runnable permissionRequest = this::requestQueuedPermissions;
    // folders at the last point we looked: only a count above it is one the user just added
    private final AtomicInteger knownPairs = new AtomicInteger(-1);
    private volatile Path syncConfigPath;
    String currentUploadSession = null;
    CompletableFuture<Boolean> gotPermissions = new CompletableFuture<>();

    ServiceWorkerClient serviceWorker;
    ProgressDialog progressDialog;

    // for handling file upload, set a static value, any number you like
    // this value will be used by WebChromeClient during file upload
    private static final int file_chooser_activity_code = 1;
    private static final int dir_chooser_activity_code = 2;
    private static ValueCallback<Uri[]> mUploadMessageArr;

    private static final int REQUEST_ACTION_OPEN_DOCUMENT_TREE = 255;

    /** A folder chosen by the user, asked for in the activity in front: with none, nobody can be asked, which is
     *  what an empty answer says. */
    private static CompletableFuture<String> chooseDirInCurrentActivity() {
        MainActivity activity = current;
        return activity == null ? CompletableFuture.completedFuture("") : activity.chooseDirToAccess();
    }

    private CompletableFuture<String> chooseDirToAccess() {
        CompletableFuture<String> res = new CompletableFuture<>();
        // a request that is still waiting would never be answered once it is replaced
        CompletableFuture<String> pending = chosenHostDir;
        chosenHostDir = res;
        if (pending != null)
            pending.complete("");
        StorageManager sm = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
        Intent intent = sm.getPrimaryStorageVolume().createOpenDocumentTreeIntent();
//            String startDir = "DCIM%2FCamera";
//            Uri uri = intent.getParcelableExtra("android.provider.extra.INITIAL_URI");
//            String scheme = uri.toString();
//            scheme = scheme.replace("/root/", "/document/");
//            scheme += "%3A" + startDir;
//            uri = Uri.parse(scheme);
//            intent.putExtra("android.provider.extra.INITIAL_URI", uri);
        startActivityForResult(intent, REQUEST_ACTION_OPEN_DOCUMENT_TREE);
        return res;
    }

    private boolean wantsDirectory = false; // flag set by JS

    public void notifyDirectoryRequest() {
        wantsDirectory = true;
    }

    /** The page's calendar saved or deleted something. Mirroring it into the device's calendar
     *  now is what lets the reminder of an event starting soon go off: left to the periodic
     *  sync, the event can arrive half an hour later, after its reminder was due. */
    public void calendarChanged() {
        PeergosAccount.requestCalendarSync(getApplicationContext());
    }

    /** Launch the system Files app rooted at the Peergos SAF DocumentsProvider so the
     *  WebView's "Open in file explorer" button has somewhere meaningful to go on
     *  Android (there's no filesystem mount path here — the mount is the SAF root). */
    /** Bundle the rotated peergos.&lt;N&gt;.log files in PEERGOS_PATH (up to 10, written by
     *  java.util.logging.FileHandler with pattern "peergos.%g.log") into a single text
     *  file and drop it in the user's Downloads folder via MediaStore. */
    public void downloadLogs() {
        new Thread(() -> {
            try {
                File dir = getFilesDir();
                File[] candidates = dir.listFiles((d, name) ->
                        name.startsWith("peergos.") && name.endsWith(".log"));
                if (candidates == null || candidates.length == 0) {
                    runOnUiThread(() -> Toast.makeText(this, "No logs found", Toast.LENGTH_SHORT).show());
                    return;
                }
                // FileHandler keeps the active file at generation 0 and increments older
                // rotations, so sort highest-generation first to write oldest→newest.
                List<File> ordered = new ArrayList<>(Arrays.asList(candidates));
                ordered.sort((a, b) -> logGeneration(b.getName()) - logGeneration(a.getName()));
                if (ordered.size() > 10)
                    ordered = ordered.subList(0, 10);

                String fileName = "peergos-logs-" + System.currentTimeMillis() + ".log";
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    runOnUiThread(() -> Toast.makeText(this, "Could not create download file", Toast.LENGTH_SHORT).show());
                    return;
                }
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    byte[] buf = new byte[64 * 1024];
                    for (File f : ordered) {
                        out.write(("==== " + f.getName() + " ====\n")
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        try (FileInputStream in = new FileInputStream(f)) {
                            int r;
                            while ((r = in.read(buf)) > 0)
                                out.write(buf, 0, r);
                        }
                        out.write('\n');
                    }
                }
                runOnUiThread(() -> Toast.makeText(this,
                        "Logs saved to Downloads/" + fileName, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Failed to download logs: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    public void downloadSyncLog(String label) {
        new Thread(() -> {
            try {
                Path peergosDir = Paths.get(getFilesDir().getAbsolutePath());
                Path configPath = peergosDir.resolve(SyncConfigHandler.SYNC_CONFIG_FILENAME);
                if (! Files.exists(configPath)) {
                    runOnUiThread(() -> Toast.makeText(this, "No sync config found", Toast.LENGTH_SHORT).show());
                    return;
                }
                Map<String, Object> json = (Map<String, Object>) JSONParser.parse(new String(Files.readAllBytes(configPath)));
                List<Map<String, Object>> pairs = (List<Map<String, Object>>) json.get("pairs");
                Map<String, Object> match = null;
                for (Map<String, Object> p : pairs) {
                    String link = (String) p.get("link");
                    String pairLabel = link.substring(link.lastIndexOf("/", link.indexOf("#")) + 1, link.indexOf("#"));
                    if (pairLabel.equals(label)) {
                        match = p;
                        break;
                    }
                }
                if (match == null) {
                    runOnUiThread(() -> Toast.makeText(this, "Unknown sync label", Toast.LENGTH_SHORT).show());
                    return;
                }
                String linkPath = (String) match.get("remotepath");
                String localDir = (String) match.get("localpath");
                String hash = PairLogger.hash(linkPath, localDir);
                Path rotated = PairLogger.rotatedLogPath(peergosDir, hash);
                Path current = PairLogger.currentLogPath(peergosDir, hash);
                if (! Files.exists(rotated) && ! Files.exists(current)) {
                    runOnUiThread(() -> Toast.makeText(this, "No sync log yet for this pair", Toast.LENGTH_SHORT).show());
                    return;
                }

                String fileName = "sync-" + label + "-" + System.currentTimeMillis() + ".log";
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    runOnUiThread(() -> Toast.makeText(this, "Could not create download file", Toast.LENGTH_SHORT).show());
                    return;
                }
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (Files.exists(rotated))
                        Files.copy(rotated, out);
                    if (Files.exists(current))
                        Files.copy(current, out);
                }
                runOnUiThread(() -> Toast.makeText(this,
                        "Sync log saved to Downloads/" + fileName, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Failed to download sync log: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    /** A download the page has already built in memory. A blob: url never reaches
     *  our DownloadListener, so the page hands us the bytes instead. */
    public void saveToDownloads(String filename, String mimeType, String content) {
        new Thread(() -> {
            String name = filename.replaceAll("[/\\\\:*?\"<>|]", "_");
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    runOnUiThread(() -> Toast.makeText(this, "Could not create download file", Toast.LENGTH_SHORT).show());
                    return;
                }
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    out.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                runOnUiThread(() -> Toast.makeText(this,
                        "Saved to Downloads/" + name, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Failed to save " + name + ": " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    /** How many folders are configured, or -1 before the server has started or if the
     *  file cannot be read. */
    private int readPairCount() {
        Path config = syncConfigPath;
        if (config == null)
            return -1;
        try {
            if (! config.toFile().exists())
                return 0;
            Map<String, Object> json = (Map<String, Object>) JSONParser.parse(
                    new String(Files.readAllBytes(config)));
            List<?> pairs = (List<?>) json.get("pairs");
            return pairs == null ? 0 : pairs.size();
        } catch (Exception e) {
            // unreadable or malformed: worth no more than skipping the prompt, and this
            // runs while the server is starting
            return -1;
        }
    }

    /** A folder was added, so the battery prompt is owed: raised now if this activity is on
     *  screen, and otherwise on the next resume. Committed rather than applied, so it is not
     *  lost if the app is killed in between. */
    private void batteryPromptDue() {
        getSharedPreferences("peergos-prefs", MODE_PRIVATE).edit()
                .putBoolean("battery-prompt-pending", true).commit();
        runOnUiThread(this::maybePromptBatteryOptimization);
    }

    /** Asked when a sync pair is added and Peergos is still battery optimised: whitelisting
     *  it stops the system suspending background sync. Silent once it has been granted. */
    private void maybePromptBatteryOptimization() {
        SharedPreferences prefs = getSharedPreferences("peergos-prefs", MODE_PRIVATE);
        if (! prefs.getBoolean("battery-prompt-pending", false) || ! resumed || isFinishing() || isDestroyed())
            return;
        // left pending while Peergos is exempt, so revoking that in system settings later
        // brings the ask back rather than waiting for the next folder
        if (! batteryOptimized())
            return;
        // asked once per pair added, however it is answered
        prefs.edit().putBoolean("battery-prompt-pending", false).apply();
        new AlertDialog.Builder(this)
                .setTitle("Keep syncing in the background")
                .setMessage("Android may pause Peergos while your screen is off, which can stop syncs from completing. " +
                        "Allowing Peergos to ignore battery optimisation lets sync keep running until it finishes. " +
                        "You can change this later in system settings.")
                .setPositiveButton("Allow", (d, w) -> askToIgnoreBatteryOptimizations())
                .setNegativeButton("Not now", null)
                .show();
    }

    /** Whether Android holds background sync back to save battery: passes then run only in Doze's
     *  maintenance windows, which can cut the network part way through one */
    private boolean batteryOptimized() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && ! pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void askToIgnoreBatteryOptimizations() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException notFound) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (ActivityNotFoundException none) {
                Toast.makeText(this, "This device has no battery optimisation settings", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private static int logGeneration(String name) {
        try {
            int dot1 = name.indexOf('.') + 1;
            int dot2 = name.indexOf('.', dot1);
            return Integer.parseInt(name.substring(dot1, dot2));
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    public void openMountInFiles() {
        runOnUiThread(() -> {
            String username = PeergosSession.context().map(c -> c.username).orElse(null);
            if (username == null) {
                Toast.makeText(this, "Sign in to open Peergos files", Toast.LENGTH_SHORT).show();
                return;
            }
            Uri rootUri = DocumentsContract.buildRootUri(DocumentsProviderBackend.AUTHORITY, username);
            // android.provider.action.BROWSE is the canonical way to open DocumentsUI
            // at a specific root; ACTION_VIEW is the fallback for OEM file apps that
            // don't register BROWSE.
            Intent browse = new Intent("android.provider.action.BROWSE")
                    .setDataAndType(rootUri, "vnd.android.document/root")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(browse);
            } catch (ActivityNotFoundException notFound) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW)
                            .setDataAndType(rootUri, "vnd.android.document/root")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                } catch (ActivityNotFoundException stillNotFound) {
                    Toast.makeText(this, "No file explorer app installed", Toast.LENGTH_LONG).show();
                }
            }
        });
    }


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // The system's splash, kept up until the page has drawn: in between there was a dialog
        // over an empty view while the server started, then a blank page while the bundles
        // loaded, three screens before the first one that meant anything.
        SplashScreen splash = SplashScreen.installSplashScreen(this);
        super.onCreate(savedInstanceState);
        current = this;
        // Recreated, after a theme change, or once back after the system stopped the app while it
        // was away, the activity is handed an intent it has had before. A home screen shortcut
        // opened its app then, a reminder its entry, and they don't again.
        if (savedInstanceState != null && savedInstanceState.getBoolean(STATE_PAGE_REQUESTED)
                && (AppShortcuts.opensApp(this, getIntent()) || getIntent().hasExtra(EXTRA_ENTRY_AT)))
            setIntent(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN));
        AppShortcuts.publishViews(this);
        splash.setKeepOnScreenCondition(() -> ! firstPageShown);
        System.out.println("Peergos v1");
        AppLifecycleObserver appLifecycleObserver = new AppLifecycleObserver();
        ProcessLifecycleOwner.get().getLifecycle().addObserver(appLifecycleObserver);
        SyncService.createChannel(this);
        queuePermissions(false, false, true);

        requestPermissions = registerForActivityResult(new RequestMultiplePermissions(), m -> {
            System.out.println("PERMISSIONS");
            System.out.println(m);
            gotPermissions.complete(true);
        });
        // registered on every create, so an answer given while the activity was recreated still arrives
        localNetworkRequest = registerForActivityResult(new RequestMultiplePermissions(), result -> {
            localNetworkAsking = false;
            Boolean granted = result.get(LocalNetwork.PERMISSION);
            // no answer: cancelled, as when another permission was being asked for. Asked again on the next resume.
            if (granted == null)
                return;
            CompletableFuture<Boolean> answer = localNetworkAnswer;
            if (answer != null)
                answer.complete(granted);
            if (! granted && ! localNetworkRefusalShown) {
                localNetworkRefusalShown = true;
                showLocalNetworkRefused();
            }
        });

        crypto = Main.initCrypto(new ScryptAndroid(), new BcMldsa());
        ThumbnailGenerator.setInstance(new AndroidImageThumbnailer());
        try {
            poster = new AndroidPoster(new URL("http://localhost:" + PORT), false, Optional.empty(), Optional.of("Peergos-" + UserService.CURRENT_VERSION + "-android"));
        } catch (MalformedURLException e) {
            throw new RuntimeException(e);
        }
        localDht = NetworkAccess.buildLocalDht(poster, true, crypto.hasher);
        core = NetworkAccess.buildDirectCorenode(poster);

        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            // Edge to edge, the window keeps its height under the keyboard, so the web view has to give the
            // keyboard its room itself, or a dialog sized to the viewport keeps its lower fields behind it.
            Insets keyboard = insets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, Math.max(systemBars.bottom, keyboard.bottom));
            return insets;
        });

        progressDialog = new ProgressDialog(MainActivity.this);
        progressDialog.setCancelable(true);
        progressDialog.setMessage("Loading Peergos...");

        webView = new WebView(withoutAutofill(this));
        webView.setId(R.id.webView);
        ((ViewGroup) findViewById(R.id.main)).addView(webView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // for handling Android Device [Back] key press
        webView.canGoBackOrForward(99);

        // enable text selection (in theory)
        webView.setLongClickable(true);

        // handling web page browsing mechanism
        webView.setWebViewClient(new NavigationHandler());

        // handling file upload mechanism
        webView.setWebChromeClient(new UploadHandler());

        exposeBridge();
        fence();
        getOnBackPressedDispatcher().addCallback(this, backCallback);

        ServiceWorkerController swController = ServiceWorkerController.getInstance();
        serviceWorker = new ServiceWorkerClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
//                System.out.println("in service worker. isMainFrame:" + request.isForMainFrame() + ": " + request.getUrl());

                if (isFencedOut(request.getUrl()))
                    return fencedOut();
                return super.shouldInterceptRequest(request);
            }
        };
        swController.setServiceWorkerClient(serviceWorker);

        // some other settings
        WebSettings settings = webView.getSettings();
        settings.setUserAgentString("Peergos-1.0.0-android");
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowContentAccess(true);
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);

        yubiKitManager = new YubiKitManager(this);
        yubiKitManager.startUsbDiscovery(new UsbConfiguration().setDeviceFilter(new DeviceFilter()), this::onYubiKeyDevice);

        webView.setDownloadListener(downloadListener);
        new Thread(() -> {
            awaitLocalNetworkPermission();
            SyncRunner syncer = startServer(PORT);
            LocalApiAuth auth = localAuth;
            MainActivity.this.runOnUiThread(() -> {
                if (auth == null) {
                    firstPageShown = true;
                    Toast.makeText(this, "Another app is using port " + PORT + ", which Peergos needs", Toast.LENGTH_LONG).show();
                    return;
                }
                // read now rather than at onCreate: a reminder tapped while the server was
                // starting arrived through onNewIntent in the meantime
                webView.loadUrl(auth.launchUrl(PORT) + linkFragment(getIntent()));
                pageRequested = true;
            });
            // null means another instance already started the server, and it runs its own
            // schedule. Dispatching anyway threw from the method reference's null check,
            // which killed the process part way through a sync pass.
            if (syncer != null)
                ForkJoinPool.commonPool().submit((Runnable) syncer::runNow);
        }).start();
    }

    /** From Android 17 a server on the local network (LocalNetwork.isLocal) can't be reached without a runtime
     *  permission: a connection there just times out. A server url only takes effect on a start, so this is the first
     *  we connect to one just saved. Ask, and wait for the answer before connecting. Off the main thread, as telling
     *  whether a server name is on the local network takes a lookup. */
    private void awaitLocalNetworkPermission() {
        // the server is up already, as when this activity was recreated: nothing left to connect first
        if (Build.VERSION.SDK_INT < LocalNetwork.FIRST_SDK || localAuth != null || hasLocalNetworkPermission())
            return;
        String host = PeergosApp.readSavedServerUrl(Paths.get(getFilesDir().getAbsolutePath())).map(url -> {
            try {
                return new URL(url).getHost();
            } catch (MalformedURLException e) {
                return null;
            }
        }).orElse(null);
        if (host == null)
            return;
        boolean local;
        try {
            // a slow lookup mustn't hold up the first page: a server it can't place in time isn't asked about
            local = CompletableFuture.supplyAsync(() -> LocalNetwork.isLocal(host, LocalNetwork.ownSubnets())).get(2, TimeUnit.SECONDS);
        } catch (Exception slow) {
            local = false;
        }
        if (! local)
            return;
        CompletableFuture<Boolean> answer;
        synchronized (MainActivity.class) {
            // asked once a start: a refusal isn't asked about again each time the activity is recreated
            if (localNetworkAnswer == null)
                localNetworkAnswer = new CompletableFuture<>();
            answer = localNetworkAnswer;
        }
        if (answer.isDone())
            return;
        runOnUiThread(() -> {
            MainActivity live = current;
            if (live != null)
                live.maybeAskForLocalNetwork();
        });
        try {
            // left unanswered, as by leaving the app, the server starts anyway, and is asked about again on return
            answer.get(2, TimeUnit.MINUTES);
        } catch (Exception unanswered) {}
    }

    private boolean hasLocalNetworkPermission() {
        return ActivityCompat.checkSelfPermission(getApplicationContext(), LocalNetwork.PERMISSION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Only from an activity on screen, and one question at a time: a second would be cancelled at once. */
    private void maybeAskForLocalNetwork() {
        CompletableFuture<Boolean> answer = localNetworkAnswer;
        if (answer == null || answer.isDone() || localNetworkAsking || ! resumed || isFinishing() || isDestroyed())
            return;
        if (hasLocalNetworkPermission()) {
            answer.complete(true);
            return;
        }
        localNetworkAsking = true;
        localNetworkRequest.launch(new String[]{LocalNetwork.PERMISSION});
    }

    /** Without the permission a connection to the server just times out, so say why it can't be reached. Once a
     *  start, however often the activity is recreated. */
    private void showLocalNetworkRefused() {
        new AlertDialog.Builder(this)
                .setTitle("Peergos may not reach your server")
                .setMessage("Your server looks to be on your local network or a VPN, and Android only lets Peergos "
                        + "reach those with the Nearby devices permission. You can allow it in the app's settings.")
                .setPositiveButton("Open settings", (d, w) -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null))))
                .setNegativeButton("Not now", null)
                .show();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String fragment = linkFragment(intent);
        if (fragment.isEmpty() || ! pageRequested)
            return;
        // the page follows a fragment change itself, signed in or not, without a reload
        webView.evaluateJavascript("window.location.hash = " + JSONObject.quote(fragment) + ";", null);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_PAGE_REQUESTED, pageRequested);
    }

    /** The web app's link for what this intent asks to open, or empty for nothing in particular. */
    String linkFragment(Intent intent) {
        if (AppShortcuts.opensApp(this, intent))
            return AppShortcuts.linkFragment(this, intent);
        // Recents starting the app again from nothing hands it the reminder's intent, as AppShortcuts says
        if (intent == null || ! intent.hasExtra(EXTRA_ENTRY_AT)
                || (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0)
            return "";
        try {
            JSONObject args = new JSONObject();
            String id = intent.getStringExtra(EXTRA_ENTRY_ID);
            if (id != null)
                args.put("entry", new JSONObject()
                        .put("id", id)
                        .put("at", intent.getLongExtra(EXTRA_ENTRY_AT, 0)));
            JSONObject props = new JSONObject().put("app", "Calendar").put("args", args);
            return "#" + Uri.encode(props.toString());
        } catch (JSONException e) {
            return "";
        }
    }

    /** When a renderer was last lost, so that losing them one after another ends rather than loops. */
    private static long rendererLostAt = -1;
    /** Two activities alive at once share the renderer, and both hear of one loss. */
    private final long createdAt = SystemClock.elapsedRealtime();

    class NavigationHandler extends WebViewClient {
        /** The renderer crashed, or Android ended it to free memory. Its WebView can't be used again, and
         *  one left unhandled takes the app down with it, so the activity starts over: a new WebView loads
         *  the app afresh, as when the activity is recreated. Lost again within half a minute, the app
         *  stops as it did before. */
        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            System.err.println("WebView renderer gone, crashed: " + detail.didCrash());
            long now = SystemClock.elapsedRealtime();
            boolean again = rendererLostAt >= 0 && createdAt > rendererLostAt && now - rendererLostAt < 30_000;
            rendererLostAt = now;
            if (again)
                return false;
            ViewGroup parent = (ViewGroup) view.getParent();
            if (parent != null)
                parent.removeView(view);
            view.destroy();
            recreate();
            return true;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if ("peergos-app".equals(request.getUrl().getScheme())) {
                // the error page's retry: a fresh launch code, the last one being spent
                if ("retry".equals(request.getUrl().getHost()) && localAuth != null)
                    webView.loadUrl(localAuth.launchUrl(PORT));
                return true;
            }
            String encodedPath = request.getUrl().getEncodedPath();
            boolean isDownload = encodedPath != null && encodedPath.startsWith("/" + Constants.ANDROID_FILE_REFLECTOR);
            if (isDownload) {
                downloadFile(request.getUrl());
                return true;
            }
            if (request.isForMainFrame() && isServer(request.getUrl()) && proxyFenced) {
                String url = request.getUrl().toString();
                unfence(() -> webView.loadUrl(url));
                return true;
            }
            if (! request.isForMainFrame() || isOurs(request.getUrl()) || isServer(request.getUrl()))
                return false;
            openExternally(request.getUrl());
            return true;
        }

//        @Nullable
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view,
                                                          WebResourceRequest request) {
//            System.out.println("in webview client. isMainFrame:"+request.isForMainFrame() +": " + request.getUrl());
            WebResourceResponse probe = rtcProbe(request.getUrl());
            if (probe != null)
                return probe;
            return serviceWorker.shouldInterceptRequest(request);
//            return null;
//            return super.shouldInterceptRequest(view, request);
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            rtcFenced = false;
            if (url.startsWith(OUR_ORIGIN + "/") && cardDetails == null)
                fence();
            // the first page loads behind the splash; a later one gets the dialog
            if (firstPageShown)
                progressDialog.show();
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            progressDialog.dismiss();
            if (url.startsWith(OUR_ORIGIN + "/")) {
                if (bridgeShim != null && ! shimAtDocumentStart)
                    webView.evaluateJavascript(bridgeShim, null);
                injectWebAuthnPolyfill();
            }
            if (! firstPageShown)
                revealOncePainted(0);
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
            updateBackCallback();
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            super.onReceivedError(view, request, error);
            // Only the page itself: this is called for every resource, and a frame or an image
            // that fails to load is no reason to replace the whole page. The page comes from
            // our own server on this phone, so what failed is that, not the internet.
            if (! request.isForMainFrame())
                return;
            webView.loadUrl("file:///android_asset/load-error.html");
            progressDialog.dismiss();
            firstPageShown = true;
        }
    }

    /** The page has finished loading, but it shows nothing until its scripts have run, its
     *  app has mounted and the view has drawn a frame of it, and the splash should outlast
     *  that blank page: asked every 50 ms whether the app has put anything in its element,
     *  for two seconds at most, and then the view says when it has drawn. */
    private void revealOncePainted(int asked) {
        if (firstPageShown)
            return;
        if (webView == null || asked >= 40) {
            firstPageShown = true;
            return;
        }
        webView.evaluateJavascript("(function () { var app = document.getElementById('app'); return app != null && app.childElementCount > 0; })()", mounted -> {
            if (! "true".equals(mounted)) {
                new Handler(Looper.getMainLooper()).postDelayed(() -> revealOncePainted(asked + 1), 50);
                return;
            }
            // destroyed since (its activity ended, or its renderer was lost), it would throw here
            if (webView.getParent() == null)
                return;
            webView.postVisualStateCallback(0, new WebView.VisualStateCallback() {
                @Override
                public void onComplete(long requestId) {
                    firstPageShown = true;
                }
            });
        });
    }

    private void downloadFile(Uri uri) {
        // only what our own server reflects: the download manager would fetch any other host, in cleartext too
        if (! isOurs(uri))
            return;
        new Thread(() -> {
            System.out.println("onDownloadStart");
            String path = uri.getEncodedPath();
            String withAction = path.substring(path.indexOf(Constants.ANDROID_FILE_REFLECTOR) + Constants.ANDROID_FILE_REFLECTOR.length());
            String action = withAction.split("/")[0];
            String rest = withAction.substring(action.length() + 1);
            if (action.equals("file")) {
                AbsoluteCapability cap = AbsoluteCapability.fromLink(rest);
                NetworkAccess network = buildLocalhostNetwork();
                FileWrapper file = network.getFile(cap, "").join().get();
                String filename = file.getName();
                enqueueDownload(uri, filename, file.getFileProperties().mimeType);
            } else if (action.equals("zip")) {
                List<AbsoluteCapability> caps = Arrays.stream(rest.split("\\$"))
                        .map(AbsoluteCapability::fromLink)
                        .collect(Collectors.toList());
                NetworkAccess network = buildLocalhostNetwork();
                Set<FileWrapper> files = network.retrieveAll(caps.stream().map(cap -> new EntryPoint(cap, "")).collect(Collectors.toList())).join();
                String filename = files.size() == 1 ? files.stream().findFirst().get().getName() + ".zip" : "archive-" + LocalDateTime.now() + ".zip";
                System.out.println("Download manager downloading zip..");
                enqueueDownload(uri, filename, "application/zip");
            } else if (action.equals("entry") || action.equals("entry-zip")) {
                // an entry inside a zip has no capability of its own, so the url names the
                // archive's, and the paths within it that the server is to take out
                boolean asZip = action.equals("entry-zip");
                String name = uri.getQueryParameter("name");
                if (name == null || name.isEmpty())
                    name = asZip ? "archive.zip" : "download";
                String filename = name.substring(name.lastIndexOf('/') + 1);
                String mimeType = uri.getQueryParameter("mime");
                enqueueDownload(uri, filename, asZip || mimeType == null ? "application/zip" : mimeType);
            }
        }).start();
    }

    private void enqueueDownload(Uri uri, String filename, String mimeType) {
        DownloadManager.Request request = new DownloadManager.Request(uri);
        request.setTitle(filename);
        request.setDescription("Downloading file...");
        request.setMimeType(mimeType);
        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        request.setDestinationUri(Uri.fromFile(downloads.toPath().resolve(filename).toFile()));
        DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
        // what it downloads is served from this process, which has to stay up until it is done
        DownloadForegroundService.track(MainActivity.this, dm.enqueue(request));

        MainActivity.this.runOnUiThread(() -> Toast.makeText(getApplicationContext(), "Downloading...", Toast.LENGTH_SHORT).show());
    }

    /** The MIME types of an input's accept list (image/*, .vcf), or none, for any file, when one has no type here */
    static String[] mimeTypes(String[] accept) {
        Set<String> types = new LinkedHashSet<>();
        for (String list : accept)
            for (String item : list.split(",")) {
                String a = item.trim().toLowerCase(Locale.ROOT);
                if (a.isEmpty())
                    continue;
                String type = a.startsWith(".") ? MimeTypeMap.getSingleton().getMimeTypeFromExtension(a.substring(1)) : a.contains("/") ? a : null;
                if (type == null)
                    return new String[0];
                types.add(type);
            }
        return types.toArray(new String[0]);
    }

    public class UploadHandler extends WebChromeClient {
        // Without these the WebView reports video fullscreen as unsupported and greys out the button
        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (fullscreenView != null) {
                callback.onCustomViewHidden();
                return;
            }
            fullscreenView = view;
            fullscreenCallback = callback;
            view.setBackgroundColor(0xFF000000);
            ((FrameLayout) getWindow().getDecorView()).addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            WindowInsetsControllerCompat bars = new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
            bars.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsetsCompat.Type.systemBars());
            updateBackCallback();
        }

        @Override
        public void onHideCustomView() {
            exitFullscreen();
        }

        @SuppressLint("NewApi")
        @Override
        public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> valueCallback, FileChooserParams fileChooserParams) {
            // Save the callback for handling the selected file
            mUploadMessageArr = valueCallback;

            if (wantsDirectory) {
                wantsDirectory = false;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                MainActivity.this.startActivityForResult(intent, dir_chooser_activity_code);
                return true;
            }

            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);

            // what the page's input accepts, and one file or several, as a browser's picker does
            String[] types = mimeTypes(fileChooserParams.getAcceptTypes());
            intent.setType(types.length == 1 ? types[0] : "*/*");
            if (types.length > 1)
                intent.putExtra(Intent.EXTRA_MIME_TYPES, types);

            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, fileChooserParams.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);

            Intent chooserIntent = Intent.createChooser(intent, "Choose file(s)");
            MainActivity.this.startActivityForResult(chooserIntent, file_chooser_activity_code);
            return true;
        }

        @Override
        public boolean onCreateWindow(WebView view, boolean dialog, boolean userGesture, android.os.Message resultMsg) {
            if (! userGesture)
                return false;
            // one pop-up at a time: a second would leave the first over the page with no way to close it
            closeCardDetails();
            cardDetails = new WebView(withoutAutofill(MainActivity.this));
            view.addView(cardDetails);
            AbsoluteLayout.LayoutParams params = new AbsoluteLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 0);
            cardDetails.setLayoutParams(params);
            view.scrollTo(0, 0);

            WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
            transport.setWebView(cardDetails);
            unfence(resultMsg::sendToTarget);
            updateBackCallback();

            WebSettings settings = cardDetails.getSettings();
            settings.setUserAgentString("Peergos-1.0.0-android-payment");
            settings.setJavaScriptEnabled(true);

            cardDetails.setWebViewClient(new WebViewClient() {
                /** It shares the main window's renderer, whose own handler starts the activity over. */
                @Override
                public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                    if (cardDetails == view)
                        closeCardDetails();
                    else
                        view.destroy();
                    return true;
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    Uri url = request.getUrl();
                    String host = url.getHost();
                    if (host != null && (host.equals("peergos.net") || host.endsWith(".peergos.net")))
                        return false;
                    // This window is for the payment pages. Any other site a link opens in a window of its
                    // own - peergos.org from the sign-in logo, help pages - goes to the browser, as the main
                    // frame's links do: refused here, it left this window up and blank.
                    String scheme = url.getScheme();
                    if ("http".equals(scheme) || "https".equals(scheme) || "mailto".equals(scheme) || "tel".equals(scheme)) {
                        openExternally(url);
                        webView.post(() -> {
                            if (cardDetails == view)
                                closeCardDetails();
                        });
                    }
                    return true;
                }
            });

            cardDetails.setWebChromeClient(new WebChromeClient() {
                @Override
                public void onCloseWindow(WebView window) {
                    super.onCloseWindow(window);
                    closeCardDetails();
                    view.requestFocus();
                }
            });

            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        // check if the chrome activity is a file choosing session
        if (requestCode == file_chooser_activity_code) {
            // Gone when the system stopped the process while the picker was open: this is a new one, and the
            // page that asked for files went with the old, so there is nobody to hand them to.
            if (mUploadMessageArr == null)
                return;
            if (resultCode == Activity.RESULT_OK && data != null) {
                Uri[] results = null;

                // Check if response is a multiple choice selection containing the results
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    // Response is a single choice selection
                    results = new Uri[]{data.getData()};
                }

                mUploadMessageArr.onReceiveValue(results);
                mUploadMessageArr = null;
            } else {
                mUploadMessageArr.onReceiveValue(null);
                mUploadMessageArr = null;
                if (resultCode != Activity.RESULT_CANCELED)
                    Toast.makeText(MainActivity.this, "Error getting file", Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == dir_chooser_activity_code) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                Uri treeUri = data.getData();

                // Recursively collect every file inside folder
                List<Uri> fileUris = getAllFilesInDirectory(treeUri);

                if (mUploadMessageArr != null) {
                    mUploadMessageArr.onReceiveValue(fileUris.toArray(new Uri[0]));
                    mUploadMessageArr = null;
                }

            } else {
                if (mUploadMessageArr != null) {
                    mUploadMessageArr.onReceiveValue(null);
                    mUploadMessageArr = null;
                }
                Toast.makeText(this, "Folder selection canceled", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQUEST_ACTION_OPEN_DOCUMENT_TREE) {
            System.out.println("Got FOLDER ACCESS");
            CompletableFuture<String> chosen = chosenHostDir;
            chosenHostDir = null;
            if (chosen == null)
                return;
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                // eg. content://com.android.externalstorage.documents/tree/primary%3ADocuments
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                chosen.complete(uri.toString());
            } else {
                // backing out of the picker still has to answer the waiting request, or the
                // sync page hangs until the app is restarted. An empty root is what it reads
                // as "closed without choosing a folder".
                chosen.complete("");
            }
        }
    }

    private List<Uri> getAllFilesInDirectory(Uri treeUri) {
        List<Uri> result = new ArrayList<>();
        if (currentUploadSession != null)
            UploadFileProvider.clearSession(currentUploadSession);
        currentUploadSession = UploadFileProvider.startSession();

        DocumentFile root = DocumentFile.fromTreeUri(this, treeUri);
        if (root == null || !root.isDirectory()) {
            return result;
        }

        traverseDirectory(root, root.getName(), result);
        return result;
    }

    private void traverseDirectory(DocumentFile dir, String relativePath, List<Uri> result) {
        for (DocumentFile file : dir.listFiles()) {
            if (file.isDirectory()) {
                traverseDirectory(file, relativePath + "/" + file.getName(), result);
            } else if (file.isFile() && file.canRead()) {
                String relPath = relativePath + "/" + file.getName();
                Uri virtualUri = UploadFileProvider.addFile(currentUploadSession, file.getUri(), relPath);
                result.add(virtualUri);
            }
        }
    }

    DownloadListener downloadListener = (url, userAgent, contentDisposition, wrongMimetype, contentLength) -> downloadFile(Uri.parse(url));

    /** The desktop runner leaves 30s between passes. Scheduled background work cannot run
     *  more often than every 15 minutes, so while the app is on screen it keeps the desktop's
     *  cadence itself, which is also what makes the cycles visible to the user. */
    private static final long ON_SCREEN_SYNC_INTERVAL_MS = 30_000;
    private static final long SETTLE_CHECK_MS = 2_000;
    private final Handler syncTicker = new Handler(Looper.getMainLooper());
    private volatile long lastSettledMs = 0;
    private final Runnable settleCheck = this::startGapWhenSettled;
    private final Runnable syncTick = () -> {
        if (! SyncWorker.onScreenCadence.get())
            return;
        if (SyncWorker.status.isPaused()) {
            scheduleTick(ON_SCREEN_SYNC_INTERVAL_MS);
            return;
        }
        long wait = msBeforeNextPass();
        if (wait > 0) {
            scheduleTick(wait);
            return;
        }
        // in process rather than through the foreground service: the app is on screen so the
        // process is staying, and a service notification every 30s would be noise. Its own thread, as the service's:
        // holding a common pool worker, it left the downloads' prefetches queued with finished files' chunks
        new Thread(() -> {
            try {
                SyncWorker.runSyncOnce(getApplicationContext(),
                        Paths.get(getFilesDir().getAbsolutePath()));
            } finally {
                startGapWhenSettled();
            }
        }, "SyncTick").start();
    };

    /** The gap runs from the moment the summary settles, green or red, rather than from the
     *  end of the pass call: a pass can return with a folder still in flight, and counting
     *  from there would start the next one early. */
    private void startGapWhenSettled() {
        if (! SyncWorker.onScreenCadence.get())
            return;
        if (SyncWorker.status.getStatus() == SyncStatus.SYNCING) {
            syncTicker.removeCallbacks(settleCheck);
            syncTicker.postDelayed(settleCheck, SETTLE_CHECK_MS);
            return;
        }
        lastSettledMs = System.currentTimeMillis();
        scheduleTick(ON_SCREEN_SYNC_INTERVAL_MS);
    }

    /** How long to hold off the next automatic pass. A pass running now is worth waiting for
     *  rather than queueing behind, and one that has just run - sync now, a folder just added,
     *  the scheduled worker - leaves the rest of the gap to run. A clock that has gone
     *  backwards syncs rather than stalling. */
    private long msBeforeNextPass() {
        if (SyncWorker.passesInFlight.get() > 0)
            return SETTLE_CHECK_MS;
        long since = System.currentTimeMillis() - Math.max(lastSettledMs, SyncWorker.lastPassEndMs.get());
        return since >= 0 && since < ON_SCREEN_SYNC_INTERVAL_MS ? ON_SCREEN_SYNC_INTERVAL_MS - since : 0;
    }

    /** Only ever one tick pending: coming back to the app while a pass is still running would
     *  otherwise leave that pass's own re-post running as a second chain. */
    private void scheduleTick(long delayMs) {
        syncTicker.removeCallbacks(settleCheck);
        syncTicker.removeCallbacks(syncTick);
        syncTicker.postDelayed(syncTick, delayMs);
    }

    private void queuePermissions(boolean calendar, boolean contacts, boolean notifications) {
        if (calendar) calendarWanted = true;
        if (contacts) contactsWanted = true;
        if (notifications) notificationsWanted = true;
        permissionAsker.removeCallbacks(permissionRequest);
        permissionAsker.postDelayed(permissionRequest, PERMISSION_GATHER_MS);
    }

    /** The sync adapters run in this process, so their writes to the calendar and contacts providers need the
     *  permissions granted to the app, not just declared in the manifest. Each is asked for once per visit rather
     *  than on every mount, so a user who says no is not asked again and again, and only once its sync is on, so a
     *  user who syncs contacts alone is not asked for the calendar. Notifications go with the calendar, as the app
     *  rings the reminders of the events it mirrors. */
    private void requestQueuedPermissions() {
        List<String> wanted = new ArrayList<>();
        if (notificationsWanted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            wanted.add(android.Manifest.permission.POST_NOTIFICATIONS);
        if (calendarWanted && ! askedForCalendar) {
            List<String> calendar = missing(android.Manifest.permission.READ_CALENDAR,
                    android.Manifest.permission.WRITE_CALENDAR);
            if (! calendar.isEmpty()) {
                askedForCalendar = true;
                wanted.addAll(calendar);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    wanted.add(android.Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (contactsWanted && ! askedForContacts) {
            List<String> contacts = missing(android.Manifest.permission.READ_CONTACTS,
                    android.Manifest.permission.WRITE_CONTACTS);
            if (! contacts.isEmpty()) {
                askedForContacts = true;
                wanted.addAll(contacts);
            }
        }
        calendarWanted = contactsWanted = notificationsWanted = false;
        List<String> ask = missing(new LinkedHashSet<>(wanted).toArray(new String[0]));
        if (! ask.isEmpty())
            ActivityCompat.requestPermissions(this, ask.toArray(new String[0]), 2);
    }

    private List<String> missing(String... permissions) {
        List<String> res = new ArrayList<>();
        for (String permission : permissions)
            if (ActivityCompat.checkSelfPermission(getApplicationContext(), permission) != PackageManager.PERMISSION_GRANTED)
                res.add(permission);
        return res;
    }

    /** Autofill would hand what is typed into the page, passwords included, to the autofill service, and
     *  Google's sends it on to Google. WebView ignores importantForAutofill, but has autofill off when its
     *  context has no AutofillManager. */
    private static Context withoutAutofill(Context context) {
        return new ContextWrapper(context) {
            @Override
            public Object getSystemService(String name) {
                return name.equals(getSystemServiceName(AutofillManager.class)) ? null : super.getSystemService(name);
            }
        };
    }

    /** A change to the page that cannot be seen, taken away two frames later. */
    private static final String UNSEEN_CHANGE = "(function () { var style = document.documentElement.style;"
            + " style.outline = '1px solid rgba(0, 0, 0, 0.01)';"
            + " requestAnimationFrame(function () { requestAnimationFrame(function () { style.outline = ''; }); }); })()";

    /** Back on screen. A WebView whose window has been hidden for ten seconds gives up its draw
     *  functor, and WebView 133 has been seen to come back showing nothing until the page next
     *  changes, which was the next touch: invalidate() and a visual state callback bring no frame.
     *  So the page is given a change shortly after the restart, and so is the payment window when
     *  it is the one on show. */
    @Override
    protected void onRestart() {
        super.onRestart();
        if (webView != null && pageRequested)
            webView.postDelayed(() -> {
                webView.evaluateJavascript(UNSEEN_CHANGE, null);
                if (cardDetails != null)
                    cardDetails.evaluateJavascript(UNSEEN_CHANGE, null);
            }, 300);
    }

    /** The changes the manifest lists are taken here, so the page and whatever was typed into it stay:
     *  recreated, the activity would start the app afresh. Its page follows a switch between light and
     *  dark through prefers-color-scheme; what a new WebView and window would take from the change is
     *  set here. */
    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        // a new WebView scales its text by the system's font size
        int textZoom = Math.round(config.fontScale * 100);
        webView.getSettings().setTextZoom(textZoom);
        if (cardDetails != null)
            cardDetails.getSettings().setTextZoom(textZoom);
        // the window behind the system bars, and their icons, are drawn from the light or dark theme
        TypedArray theme = new ContextThemeWrapper(this, R.style.Theme_Peergos)
                .obtainStyledAttributes(new int[] {android.R.attr.windowBackground});
        getWindow().setBackgroundDrawable(theme.getDrawable(0));
        theme.recycle();
        EdgeToEdge.enable(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        current = this;
        maybeAskForLocalNetwork();
        SyncPermission.CALENDAR.setAsker(calendarPermissionAsker);
        SyncPermission.CONTACTS.setAsker(contactsPermissionAsker);
        // a folder removed while the app is on screen never reaches start(), so let the count
        // fall back here. It is never raised here, or an addition would go unnoticed.
        ForkJoinPool.commonPool().execute(() -> {
            int pairs = readPairCount();
            if (pairs >= 0)
                knownPairs.updateAndGet(seen -> seen < 0 ? pairs : Math.min(seen, pairs));
        });
        maybePromptBatteryOptimization();
        SyncWorker.onScreenCadence.set(true);
        SyncService.appOnScreen();
        // opening the app should show what is true now, not what was true before it was last
        // put away, so check straight away unless a pass has just run
        scheduleTick(msBeforeNextPass());
        if (pendingOp != null) {
            try {
                yubiKitManager.startNfcDiscovery(new NfcConfiguration(), this, this::onYubiKeyDevice);
            } catch (NfcNotAvailable e) { /* NFC unavailable, USB only */ }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        SyncPermission.CALENDAR.clearAsker(calendarPermissionAsker);
        SyncPermission.CONTACTS.clearAsker(contactsPermissionAsker);
        // off screen the scheduled work takes over, so stop paying for a ticker and hand
        // any folder still needing attention back to it
        SyncWorker.onScreenCadence.set(false);
        syncTicker.removeCallbacks(syncTick);
        syncTicker.removeCallbacks(settleCheck);
        // a pass the ticker started runs outside the sync service, and off screen Android kills or freezes the
        // process mid-transfer: the service keeps the process going, its own pass waiting for this one
        if (SyncWorker.passesInFlight.get() > 0)
            SyncService.startFromBackground(this);
        if (SyncWorker.status.getStatus() == SyncStatus.ERROR)
            SyncWorker.retrySoon(this, Paths.get(getFilesDir().getAbsolutePath()));
        yubiKitManager.stopNfcDiscovery(this);
    }

    @Override
    protected void onDestroy() {
        if (current == this)
            current = null;
        // a question this activity left on screen is answered to no one once it is gone for good, so ask again
        if (isFinishing() && localNetworkAsking)
            localNetworkAsking = false;
        // a page left running goes on beside the next activity's, until the app is killed
        closeCardDetails();
        // its receiver and callback hold this activity, which then outlives it
        yubiKitManager.stopUsbDiscovery();
        // one lost with its renderer is already out of the window and destroyed
        if (webView != null && webView.getParent() != null) {
            ((ViewGroup) webView.getParent()).removeView(webView);
            webView.destroy();
        }
        super.onDestroy();
    }

    // ---- network fence ----

    // CSP does not cover WebRTC, preconnect or DNS prefetch, so a sandboxed app could send what it can
    // read to any host. The WebView has no switch for WebRTC, but it keeps every frame in one renderer,
    // and Chromium allows 500 peer connections in one: our top frame takes them all, where no app can
    // reach them to let them go, and then checks a sandboxed frame really can't make one. A proxy that
    // doesn't exist takes everything else; only dns-prefetch lookups still get out, which nothing stops.
    // App and site frames, on subdomains, only load once both are in place.

    // Served from here, not the server, where the ui's CSP doesn't reach: it tries in a subdomain frame,
    // as an app is, and in a sandboxed one inside it
    private static final String RTC_PROBE_HOST = "rtc-probe.localhost";
    private static final String RTC_PROBE = "<!DOCTYPE html><script>\n" +
            "var blocked = function () { try { new RTCPeerConnection(); return false } catch (e) { return true } };\n" +
            "var here = blocked();\n" +
            "var child = document.createElement('iframe');\n" +
            "child.sandbox = 'allow-scripts';\n" +
            "child.srcdoc = '<script>var ok = false; try { new RTCPeerConnection() } catch (e) { ok = true } parent.postMessage(ok, \"*\")<\\/script>';\n" +
            "window.addEventListener('message', function (e) {\n" +
            "    if (e.source === child.contentWindow)\n" +
            "        parent.postMessage({peergosRtcProbe: here && e.data === true}, '*');\n" +
            "});\n" +
            "document.documentElement.appendChild(child);\n" +
            "</script>";

    private static final String RTC_FILL = "(function () {\n" +
            "    var bridge = window.PeergosBridge;\n" +
            "    if (! bridge || window !== window.top) return;\n" +
            "    var report = function (ok) { bridge.postMessage(JSON.stringify({method: 'rtcFenced', args: [ok]})); };\n" +
            "    if (typeof RTCPeerConnection === 'undefined') return report(true);\n" +
            "    var held = [];\n" +
            "    Object.defineProperty(window, Symbol(), {value: held});\n" +
            "    var check = function () {\n" +
            "        var probe = document.createElement('iframe');\n" +
            "        probe.style.display = 'none';\n" +
            "        probe.src = 'http://" + RTC_PROBE_HOST + ":' + location.port + '/';\n" +
            "        window.addEventListener('message', function listener(e) {\n" +
            "            if (e.source !== probe.contentWindow) return;\n" +
            "            window.removeEventListener('message', listener);\n" +
            "            probe.remove();\n" +
            "            report(e.data && e.data.peergosRtcProbe === true);\n" +
            "        });\n" +
            "        document.documentElement.appendChild(probe);\n" +
            "    };\n" +
            "    var fill = function () {\n" +
            "        try {\n" +
            "            for (var i = 0; i < 50; i++)\n" +
            "                held.push(new RTCPeerConnection());\n" +
            "        } catch (e) {\n" +
            "            return check();\n" +
            "        }\n" +
            "        if (held.length >= 1000) return check();\n" +
            "        setTimeout(fill, 0);\n" +
            "    };\n" +
            "    fill();\n" +
            "})();";

    static volatile boolean rtcFenced = false;
    static volatile boolean proxyFenced = false;
    private int proxyChanges = 0;
    private static volatile boolean fenceFailed = false, fencedOutShown = false;

    private static final ProxyConfig NOWHERE = new ProxyConfig.Builder()
            .addProxyRule("http://nowhere.invalid:9")
            .addBypassRule("localhost")
            .addBypassRule("*.localhost")
            .build();

    private void fence() {
        if (! WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            System.err.println("This WebView can't keep apps off the network, update Android System WebView");
            fenceFailed = true;
            return;
        }
        int change = ++proxyChanges;
        ProxyController.getInstance().setProxyOverride(NOWHERE, ContextCompat.getMainExecutor(this), () -> {
            if (change == proxyChanges)
                proxyFenced = true;
        });
    }

    /** For the server's own pages, like payment, which need the network, but no app is let in till it's back */
    private void unfence(Runnable then) {
        proxyFenced = false;
        if (! WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            then.run();
            return;
        }
        ++proxyChanges;
        ProxyController.getInstance().clearProxyOverride(ContextCompat.getMainExecutor(this), then);
    }

    private void closeCardDetails() {
        if (cardDetails == null)
            return;
        WebView popUp = cardDetails;
        webView.removeView(popUp);
        cardDetails = null;
        // only removed, its page would go on running
        popUp.destroy();
        updateBackCallback();
        fence();
    }

    private static boolean isFencedOut(Uri url) {
        String host = url.getHost();
        return host != null && host.endsWith(".localhost") && ! (rtcFenced && proxyFenced);
    }

    private static WebResourceResponse rtcProbe(Uri url) {
        if (! RTC_PROBE_HOST.equals(url.getHost()) || url.getPort() != PORT)
            return null;
        Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Cross-Origin-Embedder-Policy", "require-corp");
        headers.put("Cross-Origin-Resource-Policy", "cross-origin");
        return new WebResourceResponse("text/html", "utf-8", 200, "OK", headers,
                new java.io.ByteArrayInputStream(RTC_PROBE.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private WebResourceResponse fencedOut() {
        if (fenceFailed && ! fencedOutShown) {
            fencedOutShown = true;
            runOnUiThread(() -> Toast.makeText(this, "Apps are blocked: this WebView can't keep them off the network", Toast.LENGTH_LONG).show());
        }
        return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", null, new java.io.ByteArrayInputStream(new byte[0]));
    }

    // ---- page bridge ----

    static final String OUR_ORIGIN = "http://localhost:" + PORT;

    /** Everything the page can ask of us. A javascript interface is handed to every frame of
     *  every page the webview loads, so instead the page posts a message, which only our own
     *  origin can, and window.Android is a shim over that for the web ui. */
    private static final List<String> BRIDGE_METHODS = Arrays.asList("notifyDirectoryRequest",
            "calendarChanged", "downloadLogs", "downloadSyncLog", "saveToDownloads",
            "openMountInFiles", "webauthnCreate", "webauthnGet", "pinAppShortcut", "disableAppShortcut",
            "batteryOptimized", "askToIgnoreBatteryOptimizations");

    private String bridgeShim = null;
    private boolean shimAtDocumentStart = false;

    private void exposeBridge() {
        if (! WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            System.err.println("This WebView is too old for the Peergos bridge, update Android System WebView");
            return;
        }
        Set<String> ours = Collections.singleton(OUR_ORIGIN);
        WebViewCompat.addWebMessageListener(webView, "PeergosBridge", ours, this::onBridgeMessage);
        StringBuilder shim = new StringBuilder("(function () {\n" +
                "    var bridge = window.PeergosBridge;\n" +
                "    if (! bridge || window.Android) return;\n" +
                "    var android = {};\n" +
                "    [");
        for (int i = 0; i < BRIDGE_METHODS.size(); i++)
            shim.append(i == 0 ? "" : ", ").append(JSONObject.quote(BRIDGE_METHODS.get(i)));
        shim.append("].forEach(function (method) {\n" +
                "        android[method] = function () {\n" +
                "            bridge.postMessage(JSON.stringify({method: method, args: Array.prototype.slice.call(arguments)}));\n" +
                "        };\n" +
                "    });\n" +
                "    window.Android = android;\n" +
                "})();\n");
        shim.append(RTC_FILL);
        bridgeShim = shim.toString();
        // without it the shim goes in when the page has loaded, which is harmless anywhere: only our origin gets PeergosBridge
        shimAtDocumentStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
        if (shimAtDocumentStart)
            WebViewCompat.addDocumentStartJavaScript(webView, bridgeShim, ours);
    }

    private void onBridgeMessage(WebView view, WebMessageCompat message, Uri sourceOrigin,
                                 boolean isMainFrame, JavaScriptReplyProxy reply) {
        // the app frames run other people's code, and live on subdomains, but same origin frames are no business of theirs either
        if (! isMainFrame || ! OUR_ORIGIN.equals(sourceOrigin.toString()) || message.getData() == null)
            return;
        try {
            JSONObject call = new JSONObject(message.getData());
            String method = call.getString("method");
            JSONArray args = call.optJSONArray("args");
            if (args == null)
                args = new JSONArray();
            switch (method) {
                case "notifyDirectoryRequest": notifyDirectoryRequest(); break;
                case "calendarChanged": calendarChanged(); break;
                case "downloadLogs": downloadLogs(); break;
                case "downloadSyncLog": downloadSyncLog(args.getString(0)); break;
                case "saveToDownloads": saveToDownloads(args.getString(0), args.getString(1), args.getString(2)); break;
                case "openMountInFiles": openMountInFiles(); break;
                case "webauthnCreate": webauthnCreate(args.getInt(0), args.getString(1)); break;
                case "webauthnGet": webauthnGet(args.getInt(0), args.getString(1)); break;
                case "pinAppShortcut": AppShortcuts.pin(this, optString(args, 0), optString(args, 1), optString(args, 2)); break;
                case "disableAppShortcut": AppShortcuts.disable(this, optString(args, 0)); break;
                case "rtcFenced":
                    rtcFenced = args.optBoolean(0, false);
                    fenceFailed |= ! rtcFenced;
                    break;
                // answered to the page that asked, on the bridge it asked through
                case "batteryOptimized": reply.postMessage(new JSONObject().put("batteryOptimized", batteryOptimized()).toString()); break;
                case "askToIgnoreBatteryOptimizations": askToIgnoreBatteryOptimizations(); break;
                default: System.err.println("Unknown bridge method " + method);
            }
        } catch (JSONException e) {
            System.err.println("Invalid bridge message: " + e.getMessage());
        }
    }

    /** A string argument, or null for null or none: JSONArray's own getters turn null into "null" */
    private static String optString(JSONArray args, int index) {
        return args.isNull(index) ? null : args.optString(index, null);
    }

    /** Our ui, or one of the apps it frames on a subdomain */
    private static boolean isOurs(Uri url) {
        String scheme = url.getScheme();
        if ("blob".equals(scheme) || "about".equals(scheme))
            return true;
        String host = url.getHost();
        return "http".equals(scheme) && url.getPort() == PORT && host != null
                && (host.equals("localhost") || host.endsWith(".localhost"));
    }

    /** The server we are pinned to, or a subdomain of it, like its payment pages */
    private static boolean isServer(Uri url) {
        String host = url.getHost();
        String server = serverHost;
        return url.getScheme() != null && url.getScheme().equals(serverScheme) && host != null && server != null
                && (host.equals(server) || host.endsWith("." + server));
    }

    private void openExternally(Uri url) {
        String scheme = url.getScheme();
        if (! "http".equals(scheme) && ! "https".equals(scheme) && ! "mailto".equals(scheme) && ! "tel".equals(scheme))
            return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, url));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "No app can open " + url, Toast.LENGTH_SHORT).show();
        }
    }

    // ---- WebAuthn / YubiKey bridge ----

    private void injectWebAuthnPolyfill() {
        try {
            java.io.InputStream is = getAssets().open("webauthn_polyfill.js");
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            is.close();
            webView.evaluateJavascript(baos.toString("UTF-8"), null);
        } catch (IOException e) {
            System.err.println("Failed to inject WebAuthn polyfill: " + e);
        }
    }

    /** The rp id of the server we are pinned to, if that is what was asked for */
    private static String pinnedRpId(String requested) {
        String rpId = serverHost;
        if (rpId == null)
            throw new IllegalStateException("Peergos is still starting");
        if (requested != null && ! requested.isEmpty() && ! requested.equals(rpId))
            throw new IllegalArgumentException("A security key can only be used here for " + rpId);
        return rpId;
    }

    public void webauthnCreate(int callbackId, String optionsJson) {
        try {
            JSONObject pk = new JSONObject(optionsJson).getJSONObject("publicKey");

            // Build clientDataJSON with the correct origin for server-side validation
            JSONObject rpJson = pk.getJSONObject("rp");
            String rpId = pinnedRpId(rpJson.optString("id", null));
            String origin = webauthnOrigin;

            byte[] challengeBytes = extractBytes(pk.get("challenge"));
            String clientDataJson = "{\"type\":\"webauthn.create\",\"challenge\":\""
                    + base64url(challengeBytes) + "\",\"origin\":\"" + origin
                    + "\",\"crossOrigin\":false}";
            byte[] clientDataHash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(clientDataJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            // Build CTAP2 rp / user / pubKeyCredParams maps
            Map<String, Object> rp = new java.util.LinkedHashMap<>();
            rp.put("id", rpId);
            rp.put("name", rpJson.getString("name"));

            JSONObject userJson = pk.getJSONObject("user");
            Map<String, Object> user = new java.util.LinkedHashMap<>();
            user.put("id", extractBytes(userJson.get("id")));
            user.put("name", userJson.getString("name"));
            user.put("displayName", userJson.getString("displayName"));

            List<Map<String, ?>> credParams = new ArrayList<>();
            JSONArray algs = pk.getJSONArray("pubKeyCredParams");
            for (int i = 0; i < algs.length(); i++) {
                JSONObject p = algs.getJSONObject(i);
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("type", p.getString("type"));
                m.put("alg", p.getInt("alg"));
                credParams.add(m);
            }

            System.out.println("FIDO2: webauthnCreate rpId=" + rpId + " origin=" + origin + " clientDataJson=" + clientDataJson);
            pendingCallbackId = callbackId;
            pendingOp = ctap2 -> {
                Ctap2Session.CredentialData cred = ctap2.makeCredential(
                        clientDataHash, rp, user, credParams,
                        null, null, null, null, null, null, null);

                byte[] authData = cred.getAuthenticatorData();
                byte[] credId = extractCredentialId(authData);

                // Server only supports NoneAttestationStatement — strip attestation,
                // keep authData (which contains the public key).
                System.out.println("FIDO2: fmt=" + cred.getFormat() + " stripping to none attestation");
                Map<String, Object> attObj = new java.util.LinkedHashMap<>();
                attObj.put("fmt", "none");
                attObj.put("authData", authData);
                attObj.put("attStmt", new java.util.LinkedHashMap<String, Object>());
                byte[] attestationObject = Cbor.encode(attObj);

                JSONObject resp = new JSONObject();
                String credIdB64 = base64url(credId);
                resp.put("id", credIdB64);
                resp.put("rawId", credIdB64);
                resp.put("type", "public-key");
                JSONObject r = new JSONObject();
                r.put("attestationObject", base64url(attestationObject));
                r.put("clientDataJSON", base64url(
                        clientDataJson.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                resp.put("response", r);
                webAuthnCallback(callbackId, resp.toString());
            };
            runOnUiThread(() -> showFido2Dialog(callbackId, "Tap or connect your security key to register"));
        } catch (Exception e) {
            webAuthnError(callbackId, e.getMessage());
        }
    }

    public void webauthnGet(int callbackId, String optionsJson) {
        try {
            JSONObject pk = new JSONObject(optionsJson).getJSONObject("publicKey");

            String rpId = pinnedRpId(pk.optString("rpId", null));
            String origin = webauthnOrigin;

            byte[] challengeBytes = extractBytes(pk.get("challenge"));
            String clientDataJson = "{\"type\":\"webauthn.get\",\"challenge\":\""
                    + base64url(challengeBytes) + "\",\"origin\":\"" + origin
                    + "\",\"crossOrigin\":false}";
            byte[] clientDataHash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(clientDataJson.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            List<Map<String, ?>> allowList = new ArrayList<>();
            if (pk.has("allowCredentials")) {
                JSONArray allow = pk.getJSONArray("allowCredentials");
                for (int i = 0; i < allow.length(); i++) {
                    JSONObject c = allow.getJSONObject(i);
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("type", c.getString("type"));
                    m.put("id", extractBytes(c.get("id")));
                    allowList.add(m);
                }
            }

            pendingCallbackId = callbackId;
            pendingOp = ctap2 -> {
                List<Ctap2Session.AssertionData> assertions = ctap2.getAssertions(
                        rpId, clientDataHash,
                        allowList.isEmpty() ? null : allowList,
                        null, null, null, null, null);

                Ctap2Session.AssertionData assertion = assertions.get(0);
                byte[] authData = assertion.getAuthenticatorData();
                byte[] signature = assertion.getSignature();

                // Credential ID: from response if present, else from allowList
                byte[] credId = null;
                Map<String, ?> credDesc = assertion.getCredential();
                if (credDesc != null) credId = (byte[]) credDesc.get("id");
                if (credId == null && !allowList.isEmpty())
                    credId = (byte[]) allowList.get(0).get("id");

                byte[] userHandle = null;
                Map<String, ?> userMap = assertion.getUser();
                if (userMap != null) userHandle = (byte[]) userMap.get("id");

                JSONObject resp = new JSONObject();
                String credIdB64 = base64url(credId);
                resp.put("id", credIdB64);
                resp.put("rawId", credIdB64);
                resp.put("type", "public-key");
                JSONObject r = new JSONObject();
                r.put("clientDataJSON", base64url(
                        clientDataJson.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                r.put("authenticatorData", base64url(authData));
                r.put("signature", base64url(signature));
                if (userHandle != null) r.put("userHandle", base64url(userHandle));
                resp.put("response", r);
                webAuthnCallback(callbackId, resp.toString());
            };
            runOnUiThread(() -> showFido2Dialog(callbackId, "Tap or connect your security key to authenticate"));
        } catch (Exception e) {
            webAuthnError(callbackId, e.getMessage());
        }
    }

    private void showFido2Dialog(int callbackId, String message) {
        fido2Dialog = new AlertDialog.Builder(this)
                .setTitle("Security Key")
                .setMessage(message)
                .setNegativeButton("Cancel", (d, w) -> {
                    pendingOp = null;
                    yubiKitManager.stopNfcDiscovery(this);
                    yubiKitManager.stopUsbDiscovery();
                    webAuthnError(callbackId, "User cancelled");
                })
                .setCancelable(false)
                .show();
        System.out.println("FIDO2: showing dialog, starting NFC/USB discovery");
        try {
            yubiKitManager.startNfcDiscovery(new NfcConfiguration(), this, this::onYubiKeyDevice);
        } catch (NfcNotAvailable e) {
            System.out.println("FIDO2: NFC not available: " + e);
        }
        // Restart USB discovery for newly-connected devices
        yubiKitManager.stopUsbDiscovery();
        yubiKitManager.startUsbDiscovery(new UsbConfiguration().setDeviceFilter(new DeviceFilter()), this::onYubiKeyDevice);
        System.out.println("FIDO2: USB discovery (re)started");

        // YubiKit won't re-fire for an already-connected device after a discovery restart,
        // so enumerate USB devices directly and trigger the callback ourselves.
        android.hardware.usb.UsbManager usbMgr =
                (android.hardware.usb.UsbManager) getSystemService(Context.USB_SERVICE);
        for (android.hardware.usb.UsbDevice usbDev : usbMgr.getDeviceList().values()) {
            System.out.println("FIDO2: found USB device vid=0x" + Integer.toHexString(usbDev.getVendorId()) + " pid=0x" + Integer.toHexString(usbDev.getProductId()));
            UsbYubiKeyDevice yubiDev = new UsbYubiKeyDevice(usbMgr, usbDev);
            if (yubiDev.supportsConnection(FidoConnection.class) || yubiDev.supportsConnection(SmartCardConnection.class)) {
                System.out.println("FIDO2: device supports FIDO/SmartCard connection");
                if (yubiDev.hasPermission()) {
                    System.out.println("FIDO2: device has permission, triggering directly");
                    onYubiKeyDevice(yubiDev);
                } else {
                    System.out.println("FIDO2: device found but no permission yet, USB discovery will request it");
                }
            }
        }
    }

    private void onYubiKeyDevice(YubiKeyDevice device) {
        System.out.println("FIDO2: onYubiKeyDevice called, device=" + device + ", pendingOp=" + pendingOp);
        Fido2Op op = pendingOp;
        if (op == null) {
            System.out.println("FIDO2: no pending op, ignoring device");
            return;
        }
        pendingOp = null;
        runOnUiThread(() -> {
            if (fido2Dialog != null) fido2Dialog.setMessage("Processing...");
        });
        boolean isUsb = device instanceof UsbYubiKeyDevice;
        System.out.println("FIDO2: device is USB=" + isUsb + ", requesting connection");
        if (isUsb) {
            device.requestConnection(FidoConnection.class, result -> {
                System.out.println("FIDO2: FidoConnection result, success=" + result.isSuccess());
                try {
                    FidoConnection conn = result.getValue();
                    System.out.println("FIDO2: got FidoConnection, opening Ctap2Session");
                    try (Ctap2Session ctap2 = new Ctap2Session(conn)) {
                        op.run(ctap2);
                    }
                    System.out.println("FIDO2: op completed successfully");
                } catch (Exception e) {
                    System.out.println("FIDO2: op failed: " + e);
                    e.printStackTrace();
                    webAuthnError(pendingCallbackId, e.getMessage() != null ? e.getMessage() : e.toString());
                } finally {
                    runOnUiThread(() -> {
                        if (fido2Dialog != null) { fido2Dialog.dismiss(); fido2Dialog = null; }
                    });
                    yubiKitManager.stopNfcDiscovery(this);
                    yubiKitManager.stopUsbDiscovery();
                }
            });
        } else {
            device.requestConnection(SmartCardConnection.class, result -> {
                System.out.println("FIDO2: SmartCardConnection result, success=" + result.isSuccess());
                try {
                    SmartCardConnection conn = result.getValue();
                    System.out.println("FIDO2: got SmartCardConnection, opening Ctap2Session");
                    try (Ctap2Session ctap2 = new Ctap2Session(conn)) {
                        op.run(ctap2);
                    }
                    System.out.println("FIDO2: op completed successfully");
                } catch (Exception e) {
                    System.out.println("FIDO2: op failed: " + e);
                    e.printStackTrace();
                    webAuthnError(pendingCallbackId, e.getMessage() != null ? e.getMessage() : e.toString());
                } finally {
                    runOnUiThread(() -> {
                        if (fido2Dialog != null) { fido2Dialog.dismiss(); fido2Dialog = null; }
                    });
                    yubiKitManager.stopNfcDiscovery(this);
                    yubiKitManager.stopUsbDiscovery();
                }
            });
        }
    }

    private void webAuthnCallback(int callbackId, String responseJson) {
        String encoded = android.util.Base64.encodeToString(
                responseJson.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
        webView.post(() -> webView.evaluateJavascript(
                "window._webauthnSuccess(" + callbackId + ",'" + encoded + "')", null));
    }

    private void webAuthnError(int callbackId, String message) {
        String safe = (message != null ? message : "Unknown error").replace("'", "\\'");
        webView.post(() -> webView.evaluateJavascript(
                "window._webauthnError(" + callbackId + ",'" + safe + "')", null));
    }

    private static byte[] extractCredentialId(byte[] authData) {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(authData);
        buf.position(32); // rpIdHash
        byte flags = buf.get();
        buf.position(37); // skip signCount
        if ((flags & 0x40) == 0) return null; // AT flag not set
        buf.position(53); // skip aaguid
        int len = ((buf.get() & 0xFF) << 8) | (buf.get() & 0xFF);
        byte[] credId = new byte[len];
        buf.get(credId);
        return credId;
    }

    private static byte[] extractBytes(Object val) throws JSONException {
        if (val instanceof JSONArray) {
            JSONArray arr = (JSONArray) val;
            byte[] bytes = new byte[arr.length()];
            for (int i = 0; i < arr.length(); i++) bytes[i] = (byte) arr.getInt(i);
            return bytes;
        }
        if (val instanceof JSONObject) {
            JSONObject obj = (JSONObject) val;
            if ("ArrayBuffer".equals(obj.optString("_type"))) {
                JSONArray data = obj.getJSONArray("data");
                byte[] bytes = new byte[data.length()];
                for (int i = 0; i < data.length(); i++) bytes[i] = (byte) data.getInt(i);
                return bytes;
            }
        }
        throw new JSONException("Cannot extract bytes from: " + val);
    }

    private static String base64url(byte[] bytes) {
        return android.util.Base64.encodeToString(bytes,
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
    }

    // ---- end WebAuthn bridge ----

    public NetworkAccess buildLocalhostNetwork() {
        return NetworkAccess.buildToPeergosServer(Collections.emptyList(), core, localDht, poster, poster, 7_000, crypto.hasher, Collections.emptyList(), false,
                new ConfigDeviceTokenStore(getFilesDir().toPath().resolve("config")));
    }

    public static Optional<Thumbnail> generateVideoThumbnail(File f) {
        try {
            Bitmap thumb = ThumbnailUtils.createVideoThumbnail(f, new Size(400, 400), null);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            thumb.compress(Bitmap.CompressFormat.WEBP_LOSSY, 100, out);

            return Optional.of(new Thumbnail("image/webp", out.toByteArray()));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static final Object serverStart = new Object();

    /** One at a time: an activity made again at launch, as a configuration change does, starts this a second
     *  time, and two starts that both find no server running both bind the port, the second one failing. */
    public SyncRunner startServer(int port) {
        synchronized (serverStart) {
            // this process's own server is up already: no probe, which a slow answer could get wrong
            if (localAuth != null)
                return null;
            return startServerIfNotRunning(port);
        }
    }

    private SyncRunner startServerIfNotRunning(int port) {
        File privateStorage = this.getFilesDir();
        Path peergosDir = Paths.get(privateStorage.getAbsolutePath());
        System.out.println("Peergos using private storage dir: " + peergosDir);
        // make sure sqlite loads correct shared library on Android
        System.out.println("Initial runtime name: " + System.getProperty("java.runtime.name", ""));

        Path config = peergosDir.resolve("config");
        Args a = Args.parse(new String[]{
                "PEERGOS_PATH", peergosDir.toString(),
//                "-peergos-url", "https://test.peergos.net",
                "-mutable-pointers-cache", "pointer-cache.sql",
                "-account-cache-sql-file", "account-cache.sql",
                "-pki-cache-sql-file", "pki-cache.sql",
                "-bat-cache-sql-file", "bat-cache.sql",
                "pki-cache-sql-file", "pki-cache.sqlite",
                "port", port + ""
        }, config.toFile().exists() ? Optional.of(config) : Optional.empty(), false);
        a.saveToFile();
        try {
            String serverUrl = a.getArg("server-url", "https://peergos.net");
            URL target = new URL(serverUrl);
            serverHost = target.getHost();
            serverScheme = target.getProtocol();
            webauthnOrigin = target.getProtocol() + "://" + target.getHost() + (target.getPort() == -1 ? "" : ":" + target.getPort());
            // check if the local server is already running first
            URI api = new URI("http://localhost:" + port);
            AndroidPoster localPoster = new AndroidPoster(api.toURL(), false, Optional.empty(), Optional.empty());
            Hasher hasher = new ScryptAndroid();
            ContentAddressedStorage localhostDht = NetworkAccess.buildLocalDht(localPoster, true, hasher);
            boolean alreadyRunning = false;
            try {
                localhostDht.ids().join();
                alreadyRunning = true;
            } catch (Exception e){}
            if (alreadyRunning)
                return null;
            // claimed before the server is up, so no other app can take the address the WebView tries first
            if (! LoopbackForwarder.claim(port))
                return null;

            // now start the server
            HttpPoster poster = new AndroidPoster(target, AndroidPoster.isPublicServer(target), Optional.empty(), Optional.of("Peergos-" + UserService.CURRENT_VERSION + "-android"));
            ContentAddressedStorage remote = NetworkAccess.buildLocalDht(poster, true, hasher);
            // Its ids and block store properties come from disk after the first run: nothing
            // waits on the server before the page can load, and the page still loads, and a
            // cached sign-in still works, when the server cannot be reached.
            ContentAddressedStorage localDht = new RememberedServerInfo(remote, peergosDir.resolve(RememberedServerInfo.FILENAME), target.getAuthority());
            CoreNode core = NetworkAccess.buildDirectCorenode(poster);
            ContentAddressedStorage s3 = NetworkAccess.buildDirectS3Blockstore(localDht, core, poster, true, hasher).join();
            MutablePointersProxy httpMutable = new HttpMutablePointers(poster, poster);
            // Asked of the server itself, not the remembered answer, so the offline caches stay
            // in use until it really answers again. Saying "online" regardless made every call
            // try the server first, and wait out its timeout, for as long as it was unreachable.
            OnlineState online = new OnlineState(() -> remote.ids().thenApply(x -> true).exceptionally(t -> false));
            online.check(); // so that it is known by the time somebody signs in
            OnlinePoster onlinePoster = new OnlinePoster(poster, online);
            Account account = new HttpAccount(onlinePoster, onlinePoster);

            SocialNetworkProxy httpSocial = new HttpSocialNetwork(onlinePoster, onlinePoster);
            SpaceUsageProxy httpUsage = new HttpSpaceUsage(onlinePoster, onlinePoster);
            ServerMessager serverMessager = new ServerMessager.HTTP(onlinePoster);
            BatCave batCave = new HttpBatCave(onlinePoster, onlinePoster);
            HttpInstanceAdmin admin = new LocalVersionInstanceAdmin(onlinePoster);

            FileBlockCache lruCache = new FileBlockCache(a.getPeergosDir().resolve(Paths.get("blocks", "cache")),
                    MAX_BLOCK_CACHE_SIZE);
            Path offlineDir = a.getPeergosDir().resolve(Paths.get("blocks", "offline"));
            PinnedBlockCache blockCache = new PinnedBlockCache(lruCache,
                    new FileBlockCache(offlineDir.resolve("blocks"), Long.MAX_VALUE, false));
            ContentAddressedStorage locallyCachedStorage = new UnauthedCachingStorage(s3, blockCache, crypto.hasher);
            DirectOnlyStorage withoutS3 = new DirectOnlyStorage(locallyCachedStorage);

            Supplier<Connection> dbConnector = Builder.getDBConnector(a, "mutable-pointers-cache");
            JdbcIpnsAndSocial rawPointers = Builder.buildRawPointers(a, dbConnector);
            OfflinePointerCache pointerCache = new OfflinePointerCache(httpMutable, new JdbcPointerCache(rawPointers, locallyCachedStorage), online);
            OfflinePinner offlinePinner = new OfflinePinner(blockCache, offlineDir, locallyCachedStorage, pointerCache, crypto.hasher);
            offlinePinner.start(5 * 60_000L);

            SqlSupplier commands = Builder.getSqlCommands(a);
            OfflineCorenode offlineCorenode = new OfflineCorenode(core, new JdbcPkiCache(Builder.getDBConnector(a, "pki-cache-sql-file", dbConnector), commands), online);

            Origin origin = new Origin("http://localhost:" + port);
            JdbcAccount localAccount = new JdbcAccount(Builder.getDBConnector(a, "account-cache-sql-file", dbConnector), commands, origin, "localhost");
            OfflineAccountStore offlineAccounts = new OfflineAccountStore(account, localAccount, online);

            OfflineBatCache offlineBats = new OfflineBatCache(batCave, new JdbcBatCave(Builder.getDBConnector(a, "bat-cache-sql-file", dbConnector), commands));

            ThumbnailGenerator.setVideoInstance(f -> generateVideoThumbnail(f));

            Data syncArgs = new Data.Builder()
                    .putString(SyncWorker.PEERGOS_PATH, peergosDir.toString())
                    .build();
            // Use CONNECTED rather than UNMETERED because allow-on-mobile is per-pair;
            // SyncWorker checks the current network metered-ness and filters pairs.
            Constraints periodic = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .setRequiresStorageNotLow(true)
                .build();

            Constraints once = new Constraints.Builder()
                .build();

//            WorkManager.initialize(
//                    this,
//                    new Configuration.Builder()
//                            .setExecutor(Executors.newFixedThreadPool(1))
//                            .build());
            WorkManager backgroundWork = WorkManager.getInstance(this);
            syncConfigPath = peergosDir.resolve(SyncConfigHandler.SYNC_CONFIG_FILENAME);
            knownPairs.set(readPairCount());
            SyncRunner syncer = new SyncRunner() {
                @Override
                public void start() {
                    int pairs = readPairCount();
                    if (pairs >= 0) {
                        int before = knownPairs.getAndSet(pairs);
                        // recorded before it is raised: a pair can be added while the folder
                        // picker is still in front, and then it goes up on the next resume
                        if (before >= 0 && pairs > before)
                            batteryPromptDue();
                    }
                    runNow();
                    // UPDATE so constraint changes (e.g. the UNMETERED → CONNECTED switch
                    // to enable per-pair mobile-data sync) take effect on upgrade without
                    // resetting the periodic schedule.
                    backgroundWork.enqueueUniquePeriodicWork("peergos-sync",
                            ExistingPeriodicWorkPolicy.UPDATE,
                            new PeriodicWorkRequest.Builder(SyncWorker.class, 15, TimeUnit.MINUTES)
                                    .setConstraints(periodic)
                                    .setInputData(syncArgs)
                                    .setInitialDelay(Duration.of(1, ChronoUnit.MINUTES))
                                    .build());
                }

                @Override
                public void runNow() {
                    // Hand the long-running drain to SyncService — the WebView click /
                    // Activity callback that triggered this path counts as foreground
                    // so the BG-FGS restriction doesn't apply.
                    ContextCompat.startForegroundService(MainActivity.this,
                            new Intent(MainActivity.this, SyncService.class));
                }

                @Override
                public StatusHolder getStatusHolder() {
                    return SyncWorker.status;
                }

            };

            Path oldSyncConfigFile = peergosDir.resolve(SyncConfigHandler.OLD_SYNC_CONFIG_FILENAME);
            Path jsonSyncConfig = peergosDir.resolve(SyncConfigHandler.SYNC_CONFIG_FILENAME);

            boolean jsonExists = jsonSyncConfig.toFile().exists();
            SyncConfig syncConfig = jsonExists ?
                    SyncConfig.fromJson((Map<String, Object>) JSONParser.parse(new String(Files.readAllBytes(jsonSyncConfig)))) :
                    SyncConfig.fromArgs(Args.parse(new String[]{"-run-once", "true"}, Optional.of(oldSyncConfigFile), false));

            Optional<UserService.LocalAppProperties> localAppProps = Optional.of(new UserService.LocalAppProperties(peergosDir, serverUrl));
            LocalAppStorage pageStorage = new LocalAppStorage(withoutS3, crypto.hasher);
            UserService server = new UserService(pageStorage, offlineBats, crypto, offlineCorenode, offlineAccounts,
                    httpSocial, pageStorage.afterWrites(pointerCache), admin, httpUsage, serverMessager, null,
                    Optional.of(new SyncProperties(syncConfig, a.getPeergosDir(), syncer, Either.b(MainActivity::chooseDirInCurrentActivity))), localAppProps,
                    PeergosSession.mountHandler(), Optional.of(offlinePinner));

            InetSocketAddress localAPIAddress = new InetSocketAddress("localhost", port);
            List<String> appSubdomains = Arrays.asList("markup-viewer,calendar,address-book,code-editor,pdf".split(","));
            int connectionBacklog = 50;
            int handlerPoolSize = 4;
            Logging.init(a);
            server.initAndStart(localAPIAddress, Arrays.asList(), Optional.empty(), Optional.empty(),
                    Collections.emptyList(), Collections.emptyList(), appSubdomains, true,
                    Optional.empty(), Optional.empty(), Optional.empty(), true, false,
                    connectionBacklog, handlerPoolSize);
            localAuth = server.localAuth;

            return syncer;
        } catch (BindException e) {
            // another app holds the port: localAuth stays unset, and the activity says so
            return null;
        } catch (IOException | URISyntaxException e) {
            throw new RuntimeException(e);
        }
    }
}