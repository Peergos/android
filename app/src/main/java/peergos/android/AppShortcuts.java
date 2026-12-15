package peergos.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.DrawableRes;
import androidx.annotation.StringRes;
import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shortcuts on the home screen to apps installed in Peergos, as the launcher's "Add to home
 *  screen" makes them, and to the Calendar and Address Book views, in the long press menu of the
 *  Peergos icon. A tap on one opens MainActivity, which opens the page at the launcher with that
 *  app, or at that view.
 *
 *  MainActivity is exported, so any app on the phone can start it. The shortcut starts it through
 *  an activity alias that isn't exported, which no other app can start, and only an intent that
 *  came through that alias opens an app. A home screen starts a pinned shortcut as the app that
 *  made it (LauncherAppsService.startShortcutIntentsAsPublisher), so it can reach the alias. */
public class AppShortcuts {

    public static final String EXTRA_APP = "app";
    public static final String EXTRA_VIEW = "view";
    /** The views of the page with a shortcut of their own, as the page's links name them */
    public static final List<String> VIEWS = Arrays.asList("Calendar", "AddressBook");
    /** the activity-alias in the manifest */
    public static final String ALIAS = "peergos.android.AppShortcut";

    /** An installed app's name, as the web ui checks it on install, and with the "!" and suffix
     *  of a copy of a template app: it names a folder, and goes into the page's link */
    private static final Pattern APP_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_!-]{0,127}");
    private static final Pattern ICON = Pattern.compile("data:image/(png|jpeg|webp);base64,([A-Za-z0-9+/]+={0,2})");
    /** far more than a thumbnail, which is what the page sends */
    private static final int MAX_ICON_URL = 1024 * 1024;
    private static final int MAX_ICON_SIDE = 4096;
    private static final int MAX_LABEL = 64;

    /** one at a time, off the main thread, as the icon is decoded */
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    public static boolean isAppName(String name) {
        return name != null && APP_NAME.matcher(name).matches();
    }

    public static String shortcutId(String name) {
        return "app:" + name;
    }

    public static boolean isView(String view) {
        return view != null && VIEWS.contains(view);
    }

    public static String viewShortcutId(String view) {
        return "view:" + view;
    }

    /** What the home screen shows under the icon: the app's title, at most 64 characters */
    public static String label(String shown, String name) {
        if (shown == null)
            return name;
        StringBuilder kept = new StringBuilder();
        shown.codePoints().filter(c -> ! unshown(c)).forEach(kept::appendCodePoint);
        String clean = strip(kept.toString());
        if (clean.isEmpty())
            return name;
        if (clean.codePointCount(0, clean.length()) <= MAX_LABEL)
            return clean;
        return strip(clean.substring(0, clean.offsetByCodePoints(0, MAX_LABEL)));
    }

    /** Control and format characters, which turn text round or show as nothing, line and paragraph
     *  breaks, and the Hangul fillers, which show as a blank. Not the joiners, which emoji and
     *  some scripts need, nor the tags a flag of a region is made of. */
    static boolean unshown(int c) {
        if (c == 0x200C || c == 0x200D || (c >= 0xE0020 && c <= 0xE007F))
            return false;
        int type = Character.getType(c);
        return type == Character.CONTROL || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                || type == Character.PARAGRAPH_SEPARATOR || c == 0x115F || c == 0x1160 || c == 0x3164 || c == 0xFFA0;
    }

    /** Without blanks at either end, of any kind */
    private static String strip(String s) {
        int start = 0, end = s.length();
        while (start < end && blank(s.codePointAt(start)))
            start += Character.charCount(s.codePointAt(start));
        while (end > start && blank(s.codePointBefore(end)))
            end -= Character.charCount(s.codePointBefore(end));
        return s.substring(start, end);
    }

    private static boolean blank(int c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x200C || c == 0x200D;
    }

    /** The image in a data URL from the page, or null for anything else. It must be the type the
     *  URL says, by its first bytes: the decoder reads any format it knows by those, and an app's
     *  icon comes from whoever made the app. */
    public static byte[] iconData(String dataUrl) {
        if (dataUrl == null || dataUrl.isEmpty() || dataUrl.length() > MAX_ICON_URL)
            return null;
        Matcher m = ICON.matcher(dataUrl);
        if (! m.matches())
            return null;
        byte[] image;
        try {
            image = Base64.getDecoder().decode(m.group(2));
        } catch (IllegalArgumentException e) {
            return null;
        }
        return isType(m.group(1), image) ? image : null;
    }

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

    static boolean isType(String type, byte[] image) {
        switch (type) {
            case "png": return startsWith(image, 0, PNG);
            case "jpeg": return startsWith(image, 0, JPEG);
            case "webp": return startsWith(image, 0, "RIFF".getBytes(StandardCharsets.US_ASCII))
                    && startsWith(image, 8, "WEBP".getBytes(StandardCharsets.US_ASCII));
            default: return false;
        }
    }

    private static boolean startsWith(byte[] data, int at, byte[] prefix) {
        if (data.length < at + prefix.length)
            return false;
        for (int i = 0; i < prefix.length; i++)
            if (data[at + i] != prefix[i])
                return false;
        return true;
    }

    /** How much smaller to read an image than it is, so it comes out at most twice the size it is
     *  shown at; or 0 to not read it at all, for an image that claims to be bigger than any icon */
    public static int sampleSize(int width, int height, int maxWidth, int maxHeight) {
        if (width <= 0 || height <= 0 || width > MAX_ICON_SIDE || height > MAX_ICON_SIDE)
            return 0;
        int sample = 1;
        while (width / sample > 2 * Math.max(1, maxWidth) || height / sample > 2 * Math.max(1, maxHeight))
            sample *= 2;
        return sample;
    }

    /** The page's link to the launcher with this app opened. A name is only letters, digits,
     *  "_", "-" and "!", so it goes into the JSON as it is. */
    public static String fragment(String name) {
        if (! isAppName(name))
            throw new IllegalArgumentException("Not an app name");
        return link("{\"app\":\"Launcher\",\"args\":{\"launch\":\"" + name + "\"}}");
    }

    /** The page's link to one of VIEWS */
    public static String viewFragment(String view) {
        if (! isView(view))
            throw new IllegalArgumentException("Not a view with a shortcut");
        return link("{\"app\":\"" + view + "\"}");
    }

    private static String link(String json) {
        StringBuilder out = new StringBuilder("#");
        for (byte b : json.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-')
                out.append(c);
            else
                out.append('%').append(String.format("%02X", b & 0xff));
        }
        return out.toString();
    }

    /** Whether an intent was sent to the alias, which only our own shortcuts can be
     *  @param ours this app's package
     *  @param toPackage the package of the component the intent was sent to
     *  @param toClass its class */
    public static boolean throughAlias(String ours, String toPackage, String toClass) {
        return ours != null && ours.equals(toPackage) && ALIAS.equals(toClass);
    }

    /** True for an intent from one of our shortcuts */
    public static boolean opensApp(Context context, Intent intent) {
        ComponentName to = intent == null ? null : intent.getComponent();
        return to != null && throughAlias(context.getPackageName(), to.getPackageName(), to.getClassName());
    }

    /** The link for a shortcut's intent, or empty for one that opens nothing.
     *  @param fromHistory Recents starting the app again from nothing hands it the intent it was
     *                     first started with; the app was opened then, and isn't asked for again */
    public static String linkFragment(boolean fromHistory, String name) {
        return fromHistory || ! isAppName(name) ? "" : fragment(name);
    }

    /** The link for a shortcut to a view, or empty, as linkFragment */
    public static String viewLinkFragment(boolean fromHistory, String view) {
        return fromHistory || ! isView(view) ? "" : viewFragment(view);
    }

    public static String linkFragment(Context context, Intent intent) {
        if (! opensApp(context, intent))
            return "";
        boolean fromHistory = (intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        String view = intent.getStringExtra(EXTRA_VIEW);
        if (view != null) {
            String fragment = viewLinkFragment(fromHistory, view);
            if (! fragment.isEmpty())
                ShortcutManagerCompat.reportShortcutUsed(context, viewShortcutId(view));
            return fragment;
        }
        String name = intent.getStringExtra(EXTRA_APP);
        String fragment = linkFragment(fromHistory, name);
        if (! fragment.isEmpty())
            ShortcutManagerCompat.reportShortcutUsed(context, shortcutId(name));
        return fragment;
    }

    /** Asks the home screen to take a shortcut to the app. It asks the user where to put it, or,
     *  if it can't take one, the user is told so. */
    public static void pin(Context from, String name, String shown, String icon) {
        Context context = from.getApplicationContext();
        if (! isAppName(name)) {
            toast(context, R.string.app_shortcut_bad_app);
            return;
        }
        worker.execute(() -> {
            try {
                if (! ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
                    toast(context, R.string.app_shortcut_unsupported);
                    return;
                }
                String label = label(shown, name);
                Intent open = opener(context).putExtra(EXTRA_APP, name);
                ShortcutInfoCompat shortcut = new ShortcutInfoCompat.Builder(context, shortcutId(name))
                        .setShortLabel(label)
                        .setLongLabel(label)
                        .setIcon(icon(context, iconData(icon)))
                        .setIntent(open)
                        .build();
                List<ShortcutInfoCompat> one = Collections.singletonList(shortcut);
                // Asked for again, a shortcut already there is sent to the home screen as it was,
                // so it is brought up to date first: a new title or icon. And if it was disabled,
                // because the app was removed, pinning it would throw.
                ShortcutManagerCompat.enableShortcuts(context, one);
                ShortcutManagerCompat.updateShortcuts(context, one);
                if (! ShortcutManagerCompat.requestPinShortcut(context, shortcut, null))
                    toast(context, R.string.app_shortcut_unsupported);
            } catch (RuntimeException e) {
                System.err.println("App shortcut failed: " + e);
                toast(context, R.string.app_shortcut_failed);
            }
        });
    }

    /** What a shortcut starts. The launcher's own action and category, as the Peergos icon starts
     *  the app with: Android brings back a task for an intent like the one that began it, and puts
     *  a second MainActivity on top for any other (ActivityStarter.complyActivityFlags,
     *  Task.isSameIntentFilter). So a tap on the icon after a shortcut began the task brings it
     *  back. The alias, not the action, tells a shortcut apart. */
    private static Intent opener(Context context) {
        return new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(new ComponentName(context, ALIAS))
                // the running activity, which serves the page, rather than a second one
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    /** Puts Calendar and Address Book in the long press menu of the Peergos icon, from where they
     *  can be dragged to the home screen too. These are dynamic shortcuts, not static ones in the
     *  manifest: Android starts a static one with its task cleared (ShortcutParser adds
     *  FLAG_ACTIVITY_CLEAR_TASK), which would load the page again, and perhaps ask to sign in. */
    public static void publishViews(Context from) {
        Context context = from.getApplicationContext();
        worker.execute(() -> {
            try {
                ShortcutManagerCompat.setDynamicShortcuts(context, Arrays.asList(
                        viewShortcut(context, "Calendar", R.string.shortcut_calendar, R.string.shortcut_calendar, R.drawable.shortcut_calendar, 0),
                        viewShortcut(context, "AddressBook", R.string.shortcut_address_book_short, R.string.shortcut_address_book, R.drawable.shortcut_address_book, 1)));
            } catch (RuntimeException e) {
                System.err.println("View shortcuts not published: " + e);
            }
        });
    }

    /** The short label goes under a home screen icon, the long one in the long press menu */
    private static ShortcutInfoCompat viewShortcut(Context context, String view, @StringRes int shortLabel, @StringRes int longLabel, @DrawableRes int icon, int rank) {
        return new ShortcutInfoCompat.Builder(context, viewShortcutId(view))
                .setShortLabel(context.getString(shortLabel))
                .setLongLabel(context.getString(longLabel))
                .setIcon(IconCompat.createWithResource(context, icon))
                .setIntent(opener(context).putExtra(EXTRA_VIEW, view))
                .setRank(rank)
                .build();
    }

    /** The app was removed: a shortcut to it is greyed out, and says so when tapped */
    public static void disable(Context from, String name) {
        if (! isAppName(name))
            return;
        Context context = from.getApplicationContext();
        worker.execute(() -> {
            try {
                ShortcutManagerCompat.disableShortcuts(context, Collections.singletonList(shortcutId(name)),
                        context.getString(R.string.app_shortcut_removed));
            } catch (RuntimeException e) {
                System.err.println("App shortcut not disabled: " + e);
            }
        });
    }

    private static void toast(Context context, @StringRes int text) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(context, text, Toast.LENGTH_LONG).show());
    }

    /** The app's icon, sized for a shortcut, or Peergos's own if it has none or it can't be read.
     *  It goes in as it is, not as an adaptive icon: an app's icon isn't drawn to the adaptive
     *  icon's safe zone, and launchers fit a plain one into their shape themselves. */
    private static IconCompat icon(Context context, byte[] image) {
        Bitmap bitmap = image == null ? null : decode(image,
                ShortcutManagerCompat.getIconMaxWidth(context), ShortcutManagerCompat.getIconMaxHeight(context));
        return bitmap != null ? IconCompat.createWithBitmap(bitmap)
                : IconCompat.createWithResource(context, R.mipmap.ic_launcher);
    }

    private static Bitmap decode(byte[] image, int maxWidth, int maxHeight) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(image, 0, image.length, bounds);
        int sample = sampleSize(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight);
        if (sample == 0)
            return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        Bitmap read = BitmapFactory.decodeByteArray(image, 0, image.length, options);
        if (read == null)
            return null;
        float scale = Math.min(1f, Math.min(Math.max(1, maxWidth) / (float) read.getWidth(),
                Math.max(1, maxHeight) / (float) read.getHeight()));
        if (scale >= 1f)
            return read;
        return Bitmap.createScaledBitmap(read, Math.max(1, Math.round(read.getWidth() * scale)),
                Math.max(1, Math.round(read.getHeight() * scale)), true);
    }
}
