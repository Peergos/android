package peergos.android.calendar;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SyncResult;
import android.database.Cursor;
import android.os.Bundle;
import android.provider.CalendarContract;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import peergos.android.AndroidPoster;
import peergos.android.PeergosSession;
import peergos.android.ScryptAndroid;
import peergos.android.BcMldsa;
import peergos.android.sync.PeergosAccount;
import peergos.server.Main;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.user.HttpPoster;
import peergos.shared.storage.ContentAddressedStorage;
import peergos.shared.login.DeviceTokenStore;
import peergos.shared.user.UserContext;
import peergos.shared.user.fs.AsyncReader;

/**
 * Times calendar sync passes against an account seeded on the host by
 * {@code CalDavBench serve}, which delays every request to stand in for a real network.
 * Not part of the suite: run it on its own, with the account it printed.
 *
 * <pre>
 *   adb reverse tcp:7778 tcp:7778
 *   ./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=peergos.android.calendar.CalendarSyncBench \
 *       -Pandroid.testInstrumentationRunnerArguments.benchUser=... -Pandroid.testInstrumentationRunnerArguments.peergosPort=7778
 * </pre>
 * Timings go to logcat under the tag CalBench.
 */
@RunWith(AndroidJUnit4.class)
public class CalendarSyncBench {

    private static final String TAG = "CalBench";

    @Rule
    public GrantPermissionRule permissions = GrantPermissionRule.grant(
            android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR);

    @Test
    public void timeSyncPasses() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String user = args.getString("benchUser");
        if (user == null)
            return;
        String password = args.getString("benchPassword", "bench-password");
        String host = args.getString("peergosHost", "localhost");
        int port = Integer.parseInt(args.getString("peergosPort", "7778"));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();

        Crypto crypto = Main.initCrypto(new ScryptAndroid(), new BcMldsa());
        HttpPoster poster = new AndroidPoster(new URL("http://" + host + ":" + port), false,
                Optional.empty(), Optional.of("Peergos-android-calendar-bench"));
        ContentAddressedStorage localDht = NetworkAccess.buildLocalDht(poster, true, crypto.hasher);
        NetworkAccess network = NetworkAccess.buildViaPeergosInstance(poster, poster, localDht,
                7_000, crypto.hasher, false, DeviceTokenStore.inMemory()).join();
        UserContext session = UserContext.signIn(user, password, req -> {
            throw new IllegalStateException("no mfa");
        }, network, crypto).join();
        PeergosSession.publish(session, session.network, session.crypto);
        Account account = PeergosAccount.ensure(context, user);
        ContentResolver.setSyncAutomatically(account, CalendarContract.AUTHORITY, false);
        ContentResolver.removePeriodicSync(account, CalendarContract.AUTHORITY, Bundle.EMPTY);
        ContentResolver.cancelSync(account, CalendarContract.AUTHORITY);
        ContentProviderClient provider = context.getContentResolver()
                .acquireContentProviderClient(CalendarContract.AUTHORITY);
        CalendarSyncAdapter adapter = new CalendarSyncAdapter(context);
        try {
            pass(adapter, account, provider, "first pass (downloads everything)");
            pass(adapter, account, provider, "pass, nothing changed");
            pass(adapter, account, provider, "pass, nothing changed again");

            byte[] data = "elsewhere".getBytes(StandardCharsets.UTF_8);
            session.getUserRoot().join().uploadOrReplaceFile("elsewhere.txt", AsyncReader.build(data), data.length,
                    session.network, session.crypto, () -> false, x -> {}).join();
            pass(adapter, account, provider, "pass after a write elsewhere in the account");

            editOneEvent(context, account);
            pass(adapter, account, provider, "pass uploading a local edit");
            pass(adapter, account, provider, "pass after uploading");
        } finally {
            try {
                context.getContentResolver().delete(CalendarContract.Calendars.CONTENT_URI.buildUpon()
                        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account.name)
                        .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, account.type)
                        .build(), null, null);
            } catch (RuntimeException ignored) {
            }
            for (Account existing : AccountManager.get(context).getAccountsByType(PeergosAccount.TYPE))
                AccountManager.get(context).removeAccountExplicitly(existing);
            provider.close();
            PeergosSession.clear();
        }
    }

    private static void pass(CalendarSyncAdapter adapter, Account account, ContentProviderClient provider, String name) {
        SyncResult result = new SyncResult();
        long start = System.nanoTime();
        adapter.onPerformSync(account, Bundle.EMPTY, CalendarContract.AUTHORITY, provider, result);
        long ms = (System.nanoTime() - start) / 1_000_000;
        Log.i(TAG, String.format("%-45s %8d ms  entries=%d io=%d", name, ms, result.stats.numEntries,
                result.stats.numIoExceptions));
    }

    /** As a calendar app on the phone would: a plain update, which marks the row dirty. */
    private static void editOneEvent(Context context, Account account) {
        try (Cursor cursor = context.getContentResolver().query(CalendarContract.Events.CONTENT_URI,
                new String[]{CalendarContract.Events._ID, CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND},
                CalendarContract.Events.ACCOUNT_NAME + "=? AND " + CalendarContract.Events._SYNC_ID + "=?",
                new String[]{account.name, "e-10.ics"}, null)) {
            if (cursor == null || ! cursor.moveToFirst())
                throw new IllegalStateException("no e-10.ics on the device");
            ContentValues values = new ContentValues();
            values.put(CalendarContract.Events.TITLE, "Edited on the phone");
            values.put(CalendarContract.Events.DTSTART, cursor.getLong(1) + 40L * 24 * 3600_000);
            values.put(CalendarContract.Events.DTEND, cursor.getLong(2) + 40L * 24 * 3600_000);
            context.getContentResolver().update(CalendarContract.Events.CONTENT_URI, values,
                    CalendarContract.Events._ID + "=?", new String[]{Long.toString(cursor.getLong(0))});
        }
    }
}
