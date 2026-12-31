package peergos.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.util.Log;
import android.widget.Toast;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

public class ShareReceiverActivity extends Activity {

    private static final String TAG = "PeergosShareReceiver";
    private static final int REQUEST_CREATE = 4001;
    private static final int REQUEST_FOLDER = 4002;

    private static final String STATE_SOURCE = "peergos.share.source";
    private static final String STATE_NAME = "peergos.share.name";
    private static final String STATE_PICKER = "peergos.share.picker";
    private static final String STATE_SOURCES = "peergos.share.sources";

    private Uri sourceUri;
    private String displayName;
    /** Set instead of sourceUri when several files are shared, which go into a chosen folder. */
    private ArrayList<Uri> sourceUris;
    /** Whether the picker is up: one recreated while waiting to open it has to open it itself. */
    private boolean pickerOpen;

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (sourceUri != null) outState.putParcelable(STATE_SOURCE, sourceUri);
        if (displayName != null) outState.putString(STATE_NAME, displayName);
        outState.putBoolean(STATE_PICKER, pickerOpen);
        if (sourceUris != null) outState.putParcelableArrayList(STATE_SOURCES, sourceUris);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (savedInstanceState != null) {
            sourceUri = savedInstanceState.getParcelable(STATE_SOURCE);
            displayName = savedInstanceState.getString(STATE_NAME);
            pickerOpen = savedInstanceState.getBoolean(STATE_PICKER);
            sourceUris = savedInstanceState.getParcelableArrayList(STATE_SOURCES);
            if ((sourceUri != null || sourceUris != null) && pickerOpen) return;
        }

        Intent in = getIntent();
        String action = in == null ? null : in.getAction();
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            receiveSeveral(in);
            return;
        }
        if (!Intent.ACTION_SEND.equals(action)) {
            Toast.makeText(this, "Unsupported share action", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        sourceUri = in.getParcelableExtra(Intent.EXTRA_STREAM);
        if (sourceUri == null) {
            Toast.makeText(this, "No file to share", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        if (! isAnotherAppsContent(sourceUri)) {
            Log.w(TAG, "Refused a share from " + sourceUri.getScheme() + ":" + sourceUri.getAuthority());
            Toast.makeText(this, "This file can't be shared to Peergos", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        String mimeType = in.getType();
        if (mimeType == null) mimeType = getContentResolver().getType(sourceUri);
        if (mimeType == null) mimeType = "application/octet-stream";

        displayName = queryDisplayName(sourceUri);
        if (displayName == null) displayName = defaultName(mimeType);

        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        create.addCategory(Intent.CATEGORY_OPENABLE);
        create.setType(mimeType);
        create.putExtra(Intent.EXTRA_TITLE, displayName);
        openPickerInPeergos(create, REQUEST_CREATE);
    }

    private void receiveSeveral(Intent in) {
        ArrayList<Uri> uris = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
        if (uris != null) uris.removeIf(u -> u == null);
        if (uris == null || uris.isEmpty()) {
            Toast.makeText(this, "No file to share", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        for (Uri uri : uris) {
            if (! isAnotherAppsContent(uri)) {
                Log.w(TAG, "Refused a share from " + uri.getScheme() + ":" + uri.getAuthority());
                Toast.makeText(this, "These files can't be shared to Peergos", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
        }
        sourceUris = uris;
        openPickerInPeergos(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_FOLDER);
    }

    private void openPickerInPeergos(Intent picker, int requestCode) {
        // A share is often what starts the process, and the saved mount is then a second or two from signing in:
        // the picker waits for it, or it opens wherever the device last saved rather than in Peergos.
        new Thread(() -> {
            try {
                PeergosSession.awaitContext(PeergosSession.SIGN_IN_WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Uri rootDoc = peergosRootDocUri();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed())
                    return;
                // Without the mount the picker can't offer Peergos, and would save to the device instead
                if (rootDoc == null) {
                    askToMount();
                    return;
                }
                picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI, rootDoc);
                pickerOpen = true;
                startActivityForResult(picker, requestCode);
            });
        }, "PeergosShareSignIn").start();
    }

    private void askToMount() {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        // the activity's translucent theme would give the dialog the old Holo look
        new AlertDialog.Builder(this, night ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                        : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                .setTitle("Peergos isn't mounted")
                .setMessage("To save shared files to Peergos, open Peergos, go to Mount and enable it, then share again.")
                .setPositiveButton("Open Peergos", (d, w) -> {
                    startActivity(new Intent(this, MainActivity.class)
                            .setAction(Intent.ACTION_MAIN)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    finish();
                })
                .setNegativeButton(android.R.string.cancel, (d, w) -> finish())
                .setOnCancelListener(d -> finish())
                .show();
    }

    /** Only content another app hands over. Whatever is shared is read with Peergos' own
     *  identity, so a file: uri, or one of our own providers, would let any app have Peergos
     *  copy out its private files - its config, its caches, the drive itself - to wherever the
     *  picker then saves them. Apps share content: uris, granted to us, since Android 7. */
    private boolean isAnotherAppsContent(Uri uri) {
        String authority = uri.getAuthority();
        if (! ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || authority == null)
            return false;
        // a uri from another user or profile carries the user id in front: "10@authority"
        authority = authority.substring(authority.lastIndexOf('@') + 1);
        try {
            PackageInfo ours = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_PROVIDERS);
            if (ours.providers != null)
                for (ProviderInfo provider : ours.providers)
                    if (provider.authority != null)
                        for (String own : provider.authority.split(";"))
                            if (own.equals(authority))
                                return false;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
        return true;
    }

    private static Uri peergosRootDocUri() {
        return PeergosSession.context()
                .map(ctx -> DocumentsContract.buildDocumentUri(
                        DocumentsProviderBackend.AUTHORITY, "/" + ctx.username))
                .orElse(null);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) { finish(); return; }
        if (requestCode == REQUEST_FOLDER && sourceUris != null) { saveInto(data.getData()); return; }
        if (requestCode != REQUEST_CREATE) { finish(); return; }
        Uri target = data.getData();

        new Thread(() -> {
            long copied = -1;
            String error = null;
            try {
                copied = copy(sourceUri, target);
                Log.i(TAG, "Share copy: " + copied + " bytes from " + sourceUri + " to " + target);
            } catch (Throwable t) {
                error = t.getClass().getSimpleName() + ": " + t.getMessage();
                Log.w(TAG, "Share copy failed", t);
            }
            final long finalCopied = copied;
            final String finalError = error;
            boolean inPeergos = DocumentsProviderBackend.AUTHORITY.equals(target.getAuthority());
            runOnUiThread(() -> {
                String msg = finalError != null ? "Save failed: " + finalError
                        : "Saved " + finalCopied + " bytes" + (inPeergos ? " to Peergos" : "");
                Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show();
                finish();
            });
        }, "PeergosShareCopy").start();
    }

    private void saveInto(Uri tree) {
        new Thread(() -> {
            ContentResolver cr = getContentResolver();
            Uri folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            int saved = 0;
            String error = null;
            Set<String> taken = childNames(tree);
            for (Uri source : sourceUris) {
                try {
                    String mimeType = cr.getType(source);
                    if (mimeType == null) mimeType = "application/octet-stream";
                    String name = queryDisplayName(source);
                    if (name == null) name = defaultName(mimeType);
                    // Peergos would write over a file of the same name
                    name = freeName(name, taken);
                    taken.add(name);
                    Uri target = DocumentsContract.createDocument(cr, folder, mimeType, name);
                    if (target == null) throw new IOException("Couldn't create " + name);
                    long copied = copy(source, target);
                    Log.i(TAG, "Share copy: " + copied + " bytes from " + source + " to " + target);
                    saved++;
                } catch (Throwable t) {
                    Log.w(TAG, "Share copy failed", t);
                    if (error == null) error = t.getClass().getSimpleName() + ": " + t.getMessage();
                }
            }
            int total = sourceUris.size();
            boolean inPeergos = DocumentsProviderBackend.AUTHORITY.equals(tree.getAuthority());
            String msg = error == null
                    ? "Saved " + total + " files" + (inPeergos ? " to Peergos" : "")
                    : "Saved " + saved + " of " + total + " files. " + error;
            runOnUiThread(() -> {
                Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show();
                finish();
            });
        }, "PeergosShareCopy").start();
    }

    private Set<String> childNames(Uri tree) {
        Set<String> names = new HashSet<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (Cursor c = getContentResolver().query(children,
                new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME }, null, null, null)) {
            while (c != null && c.moveToNext())
                names.add(c.getString(0));
        } catch (Exception e) {
            Log.w(TAG, "Couldn't list " + children, e);
        }
        return names;
    }

    static String freeName(String name, Set<String> taken) {
        if (! taken.contains(name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (! taken.contains(candidate)) return candidate;
        }
    }

    private long copy(Uri source, Uri target) throws IOException {
        ContentResolver cr = getContentResolver();
        try (InputStream in = cr.openInputStream(source);
             OutputStream out = cr.openOutputStream(target)) {
            if (in == null) throw new IOException("openInputStream returned null for " + source);
            if (out == null) throw new IOException("openOutputStream returned null for " + target);
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
            // A close cannot fail, so this is where a target that uploads, as Peergos does, says whether that
            // worked, and a failed upload is a failed save. Another app's provider may hand out a pipe, which
            // can't be synced, so only Peergos' own documents are.
            if (DocumentsProviderBackend.AUTHORITY.equals(target.getAuthority()) && out instanceof FileOutputStream)
                ((FileOutputStream) out).getFD().sync();
            return total;
        }
    }

    private String queryDisplayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri,
                new String[] { DocumentsContract.Document.COLUMN_DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                if (idx >= 0) {
                    String s = c.getString(idx);
                    if (s != null && !s.isEmpty()) return s;
                }
            }
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        if (last != null && !last.isEmpty()) {
            int slash = last.lastIndexOf('/');
            return slash >= 0 ? last.substring(slash + 1) : last;
        }
        return null;
    }

    private static String defaultName(String mimeType) {
        long ts = System.currentTimeMillis();
        String ext;
        switch (mimeType) {
            case "image/jpeg": ext = ".jpg"; break;
            case "image/png":  ext = ".png"; break;
            case "image/webp": ext = ".webp"; break;
            case "video/mp4":  ext = ".mp4"; break;
            case "text/plain": ext = ".txt"; break;
            default:           ext = ""; break;
        }
        return "shared-" + ts + ext;
    }
}
