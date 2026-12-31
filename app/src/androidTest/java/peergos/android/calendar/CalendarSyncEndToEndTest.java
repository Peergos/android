package peergos.android.calendar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Collectors;

import peergos.android.AndroidPoster;
import peergos.android.PeergosSession;
import peergos.android.ScryptAndroid;
import peergos.android.BcMldsa;
import peergos.android.sync.PeergosAccount;
import peergos.server.Main;
import peergos.server.webdav.caldav.AppDataStore;
import peergos.server.webdav.caldav.CalendarStore;
import peergos.shared.Crypto;
import peergos.shared.NetworkAccess;
import peergos.shared.login.DeviceTokenStore;
import peergos.shared.storage.ContentAddressedStorage;
import peergos.shared.user.App;
import peergos.shared.user.HttpPoster;
import peergos.shared.user.UserContext;
import peergos.shared.util.PathUtil;

/**
 * The sync adapter against a real Peergos server, which is the only way to know that the
 * layout the mirror reads is the layout the calendar app writes.
 *
 * Host and port come from instrumentation args, as in {@link peergos.android.SyncEndToEndTest}.
 * The default is a local server on 7777 (web-ui's {@code ant run}) reached over
 * {@code adb reverse tcp:7777 tcp:7777}, which has to be addressed as localhost: a server
 * started that way only accepts a Host header naming itself. CI instead starts the server
 * with {@code -listen-host 0.0.0.0}, which makes SubdomainHandler accept any IPv4 Host, and
 * passes peergosHost=10.0.2.2 peergosPort=8000 to reach it as the host of the emulator.
 */
@RunWith(AndroidJUnit4.class)
public class CalendarSyncEndToEndTest {

    @Rule
    public GrantPermissionRule permissions = GrantPermissionRule.grant(
            android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR);

    private Context context;
    private UserContext session;
    private Account account;
    private ContentProviderClient provider;
    private String username;

    private Uri asSyncAdapter(Uri uri) {
        return uri.buildUpon()
                .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account.name)
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, account.type)
                .build();
    }

    @Before
    public void signUp() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Crypto crypto = Main.initCrypto(new ScryptAndroid(), new BcMldsa());
        android.os.Bundle args = InstrumentationRegistry.getArguments();
        String host = args.getString("peergosHost", "localhost");
        int port = Integer.parseInt(args.getString("peergosPort", "7777"));
        // false = not a public server: AndroidPoster then turns every GET into a POST with
        // an empty body, which is what a localhost instance accepts — HttpUtil.allowedQuery
        // rejects GETs unless the server is public. The app passes true because peergos.net
        // is public.
        HttpPoster poster = new AndroidPoster(new URL("http://" + host + ":" + port), false,
                Optional.empty(), Optional.of("Peergos-android-calendar-test"));
        ContentAddressedStorage localDht = NetworkAccess.buildLocalDht(poster, true, crypto.hasher);
        NetworkAccess network = NetworkAccess.buildViaPeergosInstance(poster, poster, localDht,
                7_000, crypto.hasher, false, DeviceTokenStore.inMemory()).join();

        username = "androidcal" + Math.abs(new Random().nextInt() % 1_000_000);
        session = UserContext.signUp(username, "test-password-1", "", network, crypto).join();
        PeergosSession.publish(session, session.network, session.crypto);
        account = PeergosAccount.ensure(context, username);
        // The test drives CalendarMirror directly, so stop the framework scheduling its own
        // pass alongside: two overlapping passes are exactly what the lock in the mirror is
        // there to prevent, and letting one run here would make the assertions racy.
        android.content.ContentResolver.setSyncAutomatically(account, CalendarContract.AUTHORITY, false);
        android.content.ContentResolver.removePeriodicSync(account, CalendarContract.AUTHORITY,
                android.os.Bundle.EMPTY);
        android.content.ContentResolver.cancelSync(account, CalendarContract.AUTHORITY);
        provider = context.getContentResolver()
                .acquireContentProviderClient(CalendarContract.AUTHORITY);
        assertNotNull(provider);
    }

    @After
    public void tearDown() {
        if (account != null) {
            try {
                context.getContentResolver().delete(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                        null, null);
            } catch (RuntimeException ignored) {
                // best effort; the account removal below takes the calendars with it
            }
            AccountManager manager = AccountManager.get(context);
            for (Account existing : manager.getAccountsByType(PeergosAccount.TYPE))
                manager.removeAccountExplicitly(existing);
        }
        if (provider != null)
            provider.close();
        PeergosSession.clear();
    }

    private CalendarStore store() {
        return new CalendarStore(session);
    }

    private static String event(String uid, String summary, String start, String end, String extra) {
        return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Peergos//test//EN\r\n"
                + "BEGIN:VEVENT\r\nUID:" + uid + "\r\nSUMMARY:" + summary + "\r\n"
                + "DTSTART:" + start + "\r\nDTEND:" + end + "\r\n" + extra
                + "END:VEVENT\r\nEND:VCALENDAR\r\n";
    }

    @Test
    public void peergosCalendarsAppearOnTheDevice() throws Exception {
        App calendar = App.init(session, "calendar").join();
        calendar.writeInternal(PathUtil.get("App.config"),
                ("{\"calendars\":[{\"name\":\"Work\",\"directory\":\"work\",\"color\":\"#ff6600\"}]}")
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/calendar.inf"),
                "{\"name\":\"Work\",\"color\":\"#ff6600\"}".getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/2024/3/standup.ics"),
                event("standup", "Daily standup", "20240315T090000Z", "20240315T100000Z", "")
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/recurring/weekly.ics"),
                event("weekly", "Weekly sync", "20240101T090000Z", "20240101T100000Z",
                        "RRULE:FREQ=WEEKLY\r\n").getBytes(StandardCharsets.UTF_8), null).join();

        int changes = new CalendarMirror(provider, account, store()).sync();
        assertTrue("the mirror should have written something, got " + changes, changes >= 2);

        long calendarId = onlyCalendar();
        assertEquals("after one pass: " + describe(calendarId), 1, countOf(calendarId, "weekly.ics"));
        assertEquals("Daily standup", titleOf(calendarId, "standup.ics"));
        assertEquals("Weekly sync", titleOf(calendarId, "weekly.ics"));

        // As the phone's calendar app does when its box is unticked.
        Uri row = ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, calendarId);
        ContentValues hidden = new ContentValues();
        hidden.put(CalendarContract.Calendars.VISIBLE, 0);
        assertEquals(1, context.getContentResolver().update(row, hidden, null, null));

        // A second pass with nothing changed must be a no-op, which is what the ETag check
        // buys: otherwise every sync rewrites every event.
        assertEquals("an unchanged calendar should cost no writes",
                0, new CalendarMirror(provider, account, store()).sync());
        assertEquals("after two passes: " + describe(calendarId), 1, countOf(calendarId, "weekly.ics"));
        try (Cursor cursor = provider.query(row, new String[]{CalendarContract.Calendars.VISIBLE}, null, null, null)) {
            assertTrue(cursor != null && cursor.moveToFirst());
            assertEquals("a calendar hidden on the phone stays hidden", 0, cursor.getInt(0));
        }

        // A deletion in Peergos removes it from the device.
        AppDataStore.ObjectRef standup = store().getObject("work", "standup.ics").orElseThrow();
        store().deleteObject("work", standup);
        new CalendarMirror(provider, account, store()).sync();
        assertEquals("deleted in Peergos, so gone from the device", 0, countOf(calendarId, "standup.ics"));
        assertEquals("the other event survives: " + describe(calendarId),
                1, countOf(calendarId, "weekly.ics"));
    }

    @Test
    public void aDeviceEditReachesPeergos() throws Exception {
        App calendar = App.init(session, "calendar").join();
        // App.config as well as the directory: without it the store also synthesises the
        // web app's default calendar, and the event would land in whichever came first.
        calendar.writeInternal(PathUtil.get("App.config"),
                "{\"calendars\":[{\"name\":\"Work\",\"directory\":\"work\"}]}"
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/calendar.inf"),
                "{\"name\":\"Work\"}".getBytes(StandardCharsets.UTF_8), null).join();
        new CalendarMirror(provider, account, store()).sync();
        assertEquals("one calendar, not the synthesised default as well", 1, calendarCount());
        long calendarId = onlyCalendar();

        // As the platform calendar app would: a plain write, so the row lands dirty.
        ContentValues values = new ContentValues();
        values.put(CalendarContract.Events.CALENDAR_ID, calendarId);
        values.put(CalendarContract.Events.TITLE, "Created on the phone");
        values.put(CalendarContract.Events.DESCRIPTION, "Notes; with, punctuation");
        values.put(CalendarContract.Events.DTSTART, 1710493200000L);
        values.put(CalendarContract.Events.DTEND, 1710496800000L);
        values.put(CalendarContract.Events.EVENT_TIMEZONE, "UTC");
        assertNotNull(context.getContentResolver().insert(CalendarContract.Events.CONTENT_URI, values));

        new CalendarMirror(provider, account, store()).sync();

        var objects = store().listObjects("work");
        assertEquals("exactly one event should have reached Peergos", 1, objects.size());
        String ics = new String(store().read(objects.get(0)), StandardCharsets.UTF_8);
        assertTrue("summary: " + ics, ics.contains("SUMMARY:Created on the phone"));
        assertTrue("the web app needs DTEND: " + ics, ics.contains("DTEND:"));
        String backslash = "\\";
        assertTrue("text should be escaped: " + ics,
                ics.contains("Notes" + backslash + "; with" + backslash + ", punctuation"));
        assertTrue("filed under the event's own UTC month",
                objects.get(0).shard.equals("2024/3"));

        // And the row is no longer dirty, so it is not uploaded again.
        assertEquals("a second pass should push nothing",
                0, new CalendarMirror(provider, account, store()).sync());
    }

    private static String task(String uid, String summary, String lines) {
        return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Peergos//test//EN\r\n"
                + "BEGIN:VTODO\r\nUID:" + uid + "\r\nSUMMARY:" + summary + "\r\n" + lines
                + "END:VTODO\r\nEND:VCALENDAR\r\n";
    }

    /**
     * CalendarContract has no table for a task, so the ones with a due date are entries in a
     * read-only calendar of their own, where their reminders can ring. It is one way: what
     * another app writes there is undone, and never reaches Peergos.
     */
    @Test
    public void tasksWithADueDateAppearInACalendarOfTheirOwn() throws Exception {
        App calendar = App.init(session, "calendar").join();
        calendar.writeInternal(PathUtil.get("App.config"),
                "{\"calendars\":[{\"name\":\"Work\",\"directory\":\"work\"},{\"name\":\"Work 2\",\"directory\":\"work2\"}]}"
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/calendar.inf"),
                "{\"name\":\"Work\"}".getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work2/calendar.inf"),
                "{\"name\":\"Work 2\"}".getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/2024/3/standup.ics"),
                event("standup", "Daily standup", "20240315T090000Z", "20240315T100000Z", "")
                        .getBytes(StandardCharsets.UTF_8), null).join();
        String rent = task("rent", "Pay the rent", "DUE:20240315T170000Z\r\nSTATUS:NEEDS-ACTION\r\n"
                + "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT30M\r\nEND:VALARM\r\n");
        calendar.writeInternal(PathUtil.get("work/tasks/rent.ics"), rent.getBytes(StandardCharsets.UTF_8), null).join();
        // the same task in a second calendar, as a CalDAV app's copy can leave it
        calendar.writeInternal(PathUtil.get("work2/tasks/rent.ics"),
                task("rent", "Pay the rent, again", "DUE:20240318T170000Z\r\n").getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/tasks/someday.ics"),
                task("someday", "Learn the cello", "").getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/tasks/done.ics"),
                task("done", "Book the flights", "DUE:20240316T170000Z\r\nSTATUS:COMPLETED\r\n")
                        .getBytes(StandardCharsets.UTF_8), null).join();

        new CalendarMirror(provider, account, store()).sync();

        assertEquals("the two calendars of events and the tasks' one", 3, calendarCount());
        long work = calendarOf("work");
        long tasks = calendarOf(CalendarMirror.TASKS_CALENDAR);
        assertEquals("Daily standup", titleOf(work, "standup.ics"));
        assertEquals("a task is not among the events: " + describe(work), 0, countOf(work, "rent.ics"));
        assertEquals("the first calendar's, of two tasks with one name", "Pay the rent", titleOf(tasks, "rent.ics"));
        assertEquals("no due date, so nowhere to show it", 0, countOf(tasks, "someday.ics"));
        assertEquals("done, so no longer shown", 0, countOf(tasks, "done.ics"));
        assertEquals("the task's reminder, half an hour before it is due", 30, reminderOf(tasks, "rent.ics"));
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                new String[]{CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL},
                CalendarContract.Calendars._ID + "=?", new String[]{Long.toString(tasks)}, null)) {
            assertTrue(cursor != null && cursor.moveToFirst());
            assertEquals("read only", CalendarContract.Calendars.CAL_ACCESS_READ, cursor.getInt(0));
        }

        assertEquals("unchanged tasks should cost no writes",
                0, new CalendarMirror(provider, account, store()).sync());

        // As another app would: a plain write, which leaves the row dirty.
        ContentValues edit = new ContentValues();
        edit.put(CalendarContract.Events.TITLE, "Changed on the phone");
        assertEquals(1, context.getContentResolver().update(CalendarContract.Events.CONTENT_URI, edit,
                CalendarContract.Events.CALENDAR_ID + "=?", new String[]{Long.toString(tasks)}));
        new CalendarMirror(provider, account, store()).sync();
        assertEquals("as Peergos has it again", "Pay the rent", titleOf(tasks, "rent.ics"));
        assertEquals(30, reminderOf(tasks, "rent.ics"));
        assertEquals("and the task in Peergos is as it was", rent,
                new String(store().read(store().getObject("work", "rent.ics").orElseThrow()), StandardCharsets.UTF_8));
        assertEquals("nothing new in Peergos either", 4, store().listObjects("work").size());

        // Moved into a calendar of events and deleted there: that entry goes, not the task.
        ContentValues move = new ContentValues();
        move.put(CalendarContract.Events.CALENDAR_ID, work);
        assertEquals(1, context.getContentResolver().update(CalendarContract.Events.CONTENT_URI, move,
                CalendarContract.Events.CALENDAR_ID + "=?", new String[]{Long.toString(tasks)}));
        assertEquals(1, context.getContentResolver().delete(CalendarContract.Events.CONTENT_URI,
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events.TITLE + "=?",
                new String[]{Long.toString(work), "Pay the rent"}));
        new CalendarMirror(provider, account, store()).sync();
        assertEquals("the task is still there, as it was", rent,
                new String(store().read(store().getObject("work", "rent.ics").orElseThrow()), StandardCharsets.UTF_8));
        assertEquals("in its own calendar again", "Pay the rent", titleOf(tasks, "rent.ics"));
        assertEquals("and in no other", 0, countOf(work, "rent.ics"));

        // Done in Peergos, so it leaves the phone's calendar.
        store().putObject("work", "rent.ics",
                task("rent", "Pay the rent", "DUE:20240315T170000Z\r\nSTATUS:COMPLETED\r\n")
                        .getBytes(StandardCharsets.UTF_8), store().getObject("work", "rent.ics"));
        new CalendarMirror(provider, account, store()).sync();
        assertEquals("done, so gone: " + describe(tasks), 0, countOf(tasks, "rent.ics"));

        // With no task left there is nothing for the calendar to hold.
        for (String name : new String[]{"rent.ics", "someday.ics", "done.ics"})
            store().deleteObject("work", store().getObject("work", name).orElseThrow());
        store().deleteObject("work2", store().getObject("work2", "rent.ics").orElseThrow());
        new CalendarMirror(provider, account, store()).sync();
        assertEquals("only the calendars of events", 2, calendarCount());
        assertEquals("Daily standup", titleOf(work, "standup.ics"));
    }

    /** By a rule Android has no reading of, as RFC 7529 has for a leap day's birthday, or longer than one call to it holds. */
    @Test
    public void anEntryAndroidRefusesLeavesTheRestSyncing() throws Exception {
        App calendar = App.init(session, "calendar").join();
        calendar.writeInternal(PathUtil.get("App.config"),
                "{\"calendars\":[{\"name\":\"Work\",\"directory\":\"work\"}]}"
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/calendar.inf"),
                "{\"name\":\"Work\"}".getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/2024/3/standup.ics"),
                event("standup", "Daily standup", "20240315T090000Z", "20240315T100000Z", "")
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/recurring/birthday.ics"),
                event("birthday", "Leap day birthday", "20240229T090000Z", "20240229T100000Z",
                        "RRULE:RSCALE=GREGORIAN;FREQ=YEARLY;SKIP=FORWARD\r\n").getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/recurring/weekly.ics"),
                event("weekly", "Weekly sync", "20240304T090000Z", "20240304T100000Z", "RRULE:FREQ=WEEKLY;COUNT=9\r\n"
                        + "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT30M\r\nEND:VALARM\r\nEND:VEVENT\r\n"
                        + "BEGIN:VEVENT\r\nUID:weekly\r\nRECURRENCE-ID:20240311T090000Z\r\nSUMMARY:Read all of it\r\n"
                        + "DTSTART:20240311T110000Z\r\nDTEND:20240311T120000Z\r\nDESCRIPTION:" + "a word or two ".repeat(50_000) + "\r\nEND:VEVENT\r\n"
                        + "BEGIN:VEVENT\r\nUID:weekly\r\nRECURRENCE-ID:20240318T090000Z\r\nSUMMARY:Weekly sync, later\r\n"
                        + "DTSTART:20240318T110000Z\r\nDTEND:20240318T120000Z\r\n")
                        .getBytes(StandardCharsets.UTF_8), null).join();
        String monthly = event("monthly", "Review", "20240305T090000Z", "20240305T100000Z", "RRULE:FREQ=MONTHLY\r\nEND:VEVENT\r\n"
                + "BEGIN:VEVENT\r\nUID:monthly\r\nRECURRENCE-ID:20240405T090000Z\r\nSUMMARY:Review moved\r\n"
                + "DTSTART:20240408T090000Z\r\nDTEND:20240408T100000Z\r\n");
        calendar.writeInternal(PathUtil.get("work/recurring/monthly.ics"), monthly.getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/tasks/long.ics"),
                task("long", "Read all of it", "DUE:20240315T170000Z\r\nDESCRIPTION:" + "a word or two ".repeat(50_000) + "\r\n")
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/tasks/odd.ics"),
                task("odd", "Alarm of no length there is", "DUE:20240315T170000Z\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\n"
                        + "TRIGGER:-PT99999999999999999999M\r\nEND:VALARM\r\n").getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/tasks/rent.ics"),
                task("rent", "Pay the rent", "DUE:20240315T170000Z\r\n").getBytes(StandardCharsets.UTF_8), null).join();

        new CalendarMirror(provider, account, store()).sync();

        long work = calendarOf("work");
        long tasks = calendarOf(CalendarMirror.TASKS_CALENDAR);
        assertEquals("Daily standup", titleOf(work, "standup.ics"));
        assertEquals("Pay the rent", titleOf(tasks, "rent.ics"));
        assertEquals("what Android refuses is left out", 0, countOf(work, "birthday.ics") + countOf(tasks, "long.ics"));
        assertEquals("of a series, only the occurrence it refuses", "Weekly sync", titleOf(work, "weekly.ics"));
        assertEquals("and not the one after it", 1,
                countOf(work, "weekly.ics" + CalendarMirror.OVERRIDE_SEPARATOR + Instant.parse("2024-03-18T09:00:00Z").toEpochMilli()));

        // That series as a pass that was stopped leaves it, its reminder yet to go in too.
        // A change to it on the phone still reaches Peergos, and nothing else does.
        leftWithoutReminder(rowOf(work, "weekly.ics"), null);
        int objects = store().listObjects("work").size();
        rename(rowOf(work, "weekly.ics"), "Weekly sync in room 2");
        // and one the phone has all of is given a rule it refuses
        store().putObject("work", "monthly.ics", monthly.replace("FREQ=MONTHLY", "RSCALE=GREGORIAN;FREQ=MONTHLY;SKIP=BACKWARD")
                .getBytes(StandardCharsets.UTF_8), store().getObject("work", "monthly.ics"));
        new CalendarMirror(provider, account, store()).sync();
        assertEquals("not a second entry beside it", objects, store().listObjects("work").size());
        String weekly = new String(store().read(store().getObject("work", "weekly.ics").orElseThrow()), StandardCharsets.UTF_8);
        assertTrue("the change", weekly.contains("SUMMARY:Weekly sync in room 2"));
        assertTrue("still with its reminder", weekly.contains("TRIGGER:-PT30M"));
        assertTrue("and with the occurrence the phone has not got", weekly.contains("SUMMARY:Read all of it"));
        assertEquals("which the phone has again", 30, reminderOf(work, "weekly.ics"));
        assertEquals("what it refused left that series as it was, with its changed occurrence", 1,
                countOf(work, "monthly.ics" + CalendarMirror.OVERRIDE_SEPARATOR + Instant.parse("2024-04-05T09:00:00Z").toEpochMilli()));
    }

    /**
     * After the pass has uploaded, and before it writes what changed in Peergos. The next
     * pass uploads it, and finds as it would have any other time that both sides changed.
     */
    @Test
    public void aChangeMadeOnThePhoneDuringASyncIsKept() throws Exception {
        App calendar = App.init(session, "calendar").join();
        calendar.writeInternal(PathUtil.get("App.config"),
                "{\"calendars\":[{\"name\":\"Work\",\"directory\":\"work\"}]}"
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/calendar.inf"),
                "{\"name\":\"Work\"}".getBytes(StandardCharsets.UTF_8), null).join();
        for (String name : List.of("dentist", "flight", "lunch"))
            calendar.writeInternal(PathUtil.get("work/2024/3/" + name + ".ics"),
                    event(name, name, "20240315T090000Z", "20240315T100000Z", "").getBytes(StandardCharsets.UTF_8), null).join();
        new CalendarMirror(provider, account, store()).sync();
        long work = onlyCalendar();

        for (String name : List.of("dentist", "flight"))
            store().putObject("work", name + ".ics", event(name, name + " moved", "20240316T090000Z", "20240316T100000Z", "")
                    .getBytes(StandardCharsets.UTF_8), store().getObject("work", name + ".ics"));
        store().deleteObject("work", store().getObject("work", "lunch.ics").orElseThrow());
        ContentResolver phone = context.getContentResolver();
        CalendarStore whileReading = new CalendarStore(session) {
            @Override
            public void readAll(Collection<ObjectRef> changed) {
                super.readAll(changed);
                try {
                    rename(rowOf(work, "dentist.ics"), "dentist with the form");
                    ContentValues reminder = new ContentValues();
                    reminder.put(CalendarContract.Reminders.EVENT_ID, ContentUris.parseId(rowOf(work, "dentist.ics")));
                    reminder.put(CalendarContract.Reminders.MINUTES, 25);
                    reminder.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
                    phone.insert(CalendarContract.Reminders.CONTENT_URI, reminder);
                    rename(rowOf(work, "lunch.ics"), "lunch at one");
                    assertEquals(1, phone.delete(rowOf(work, "flight.ics"), null, null));
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
        };
        new CalendarMirror(provider, account, whileReading).sync();
        new CalendarMirror(provider, account, store()).sync();

        List<String> titles = store().listObjects("work").stream()
                .flatMap(o -> Arrays.stream(new String(store().read(o), StandardCharsets.UTF_8).split("\r\n")))
                .filter(line -> line.startsWith("SUMMARY:")).sorted().collect(Collectors.toList());
        assertEquals("the changes made in Peergos, beside those made on the phone: a deletion was of what it showed",
                List.of("SUMMARY:dentist moved", "SUMMARY:dentist with the form (edited on this device)",
                        "SUMMARY:flight moved", "SUMMARY:lunch at one"), titles);
        assertEquals("and its reminder, set on the phone, in the copy alone", 1, store().listObjects("work").stream()
                .filter(o -> new String(store().read(o), StandardCharsets.UTF_8).contains("TRIGGER:-PT25M")).count());
        assertEquals("dentist moved", titleOf(work, "dentist.ics"));
        assertEquals("flight moved", titleOf(work, "flight.ics"));
        assertEquals("lunch at one", titleOf(work, "lunch.ics"));
    }

    /** Version 2 marked an entry as complete before its reminder went in, so what it wrote is read once more. */
    @Test
    public void anEntryAnEarlierVersionLeftWithoutItsReminderGetsItBack() throws Exception {
        App calendar = App.init(session, "calendar").join();
        calendar.writeInternal(PathUtil.get("App.config"),
                "{\"calendars\":[{\"name\":\"Work\",\"directory\":\"work\"}]}"
                        .getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/calendar.inf"),
                "{\"name\":\"Work\"}".getBytes(StandardCharsets.UTF_8), null).join();
        calendar.writeInternal(PathUtil.get("work/2024/3/dentist.ics"),
                event("dentist", "Dentist", "20240315T090000Z", "20240315T100000Z",
                        "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT30M\r\nEND:VALARM\r\n").getBytes(StandardCharsets.UTF_8), null).join();
        new CalendarMirror(provider, account, store()).sync();
        long work = onlyCalendar();
        leftWithoutReminder(rowOf(work, "dentist.ics"), "2");

        new CalendarMirror(provider, account, store()).sync();
        assertEquals(30, reminderOf(work, "dentist.ics"));
        assertEquals("nothing changed, nothing written", 0, new CalendarMirror(provider, account, store()).sync());
    }

    private void leftWithoutReminder(Uri row, String format) throws Exception {
        assertEquals(1, provider.delete(asSyncAdapter(CalendarContract.Reminders.CONTENT_URI),
                CalendarContract.Reminders.EVENT_ID + "=?", new String[]{row.getLastPathSegment()}));
        ContentValues values = new ContentValues();
        values.put(CalendarContract.Events.SYNC_DATA2, format);
        assertEquals(1, provider.update(asSyncAdapter(row), values, null, null));
    }

    /** As the phone's calendar app does. */
    private void rename(Uri row, String title) {
        ContentValues values = new ContentValues();
        values.put(CalendarContract.Events.TITLE, title);
        assertEquals(1, context.getContentResolver().update(row, values, null, null));
    }

    private Uri rowOf(long calendarId, String syncId) throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                new String[]{CalendarContract.Events._ID},
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events._SYNC_ID + "=?",
                new String[]{Long.toString(calendarId), syncId}, null)) {
            assertTrue("expected " + syncId + " on the device", cursor != null && cursor.moveToFirst());
            return ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, cursor.getLong(0));
        }
    }

    private long calendarOf(String syncId) throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                new String[]{CalendarContract.Calendars._ID},
                CalendarContract.Calendars.ACCOUNT_NAME + "=? AND " + CalendarContract.Calendars._SYNC_ID + "=?",
                new String[]{account.name, syncId}, null)) {
            assertNotNull(cursor);
            assertTrue("expected the calendar " + syncId + " on the device", cursor.moveToFirst());
            return cursor.getLong(0);
        }
    }

    /** The minutes of the entry's one reminder. */
    private int reminderOf(long calendarId, String syncId) throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Reminders.CONTENT_URI),
                new String[]{CalendarContract.Reminders.MINUTES},
                CalendarContract.Reminders.EVENT_ID + "=?", new String[]{rowOf(calendarId, syncId).getLastPathSegment()}, null)) {
            assertTrue("expected one reminder", cursor != null && cursor.getCount() == 1 && cursor.moveToFirst());
            return cursor.getInt(0);
        }
    }

    private long onlyCalendar() throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                new String[]{CalendarContract.Calendars._ID},
                CalendarContract.Calendars.ACCOUNT_NAME + "=?", new String[]{account.name}, null)) {
            assertNotNull(cursor);
            assertTrue("expected a calendar on the device", cursor.moveToFirst());
            return cursor.getLong(0);
        }
    }

    private String titleOf(long calendarId, String syncId) throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                new String[]{CalendarContract.Events.TITLE},
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events._SYNC_ID + "=?",
                new String[]{Long.toString(calendarId), syncId}, null)) {
            assertNotNull(cursor);
            assertTrue("expected " + syncId + " on the device", cursor.moveToFirst());
            return cursor.getString(0);
        }
    }

    private String describe(long calendarId) throws Exception {
        StringBuilder out = new StringBuilder();
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                new String[]{CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID,
                        CalendarContract.Events.DELETED, CalendarContract.Events.TITLE},
                CalendarContract.Events.CALENDAR_ID + "=?",
                new String[]{Long.toString(calendarId)}, null)) {
            while (cursor != null && cursor.moveToNext())
                out.append("[id=").append(cursor.getLong(0)).append(" sync=").append(cursor.getString(1))
                        .append(" del=").append(cursor.getInt(2)).append("] ");
        }
        out.append(" calendars=").append(calendarCount());
        return out.toString();
    }

    private int calendarCount() throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                new String[]{CalendarContract.Calendars._ID},
                CalendarContract.Calendars.ACCOUNT_NAME + "=?", new String[]{account.name}, null)) {
            return cursor == null ? 0 : cursor.getCount();
        }
    }

    private void dump(long calendarId) throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                new String[]{CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID,
                        CalendarContract.Events.DIRTY, CalendarContract.Events.DELETED,
                        CalendarContract.Events.ORIGINAL_SYNC_ID, CalendarContract.Events.TITLE,
                        CalendarContract.Events.RRULE},
                CalendarContract.Events.CALENDAR_ID + "=?",
                new String[]{Long.toString(calendarId)}, null)) {
            while (cursor != null && cursor.moveToNext()) {
                StringBuilder row = new StringBuilder("ROW");
                for (int i = 0; i < cursor.getColumnCount(); i++)
                    row.append(" | ").append(cursor.getColumnName(i)).append("=")
                            .append(cursor.isNull(i) ? "null" : cursor.getString(i));
                android.util.Log.w("PeergosCalendarTest", row.toString());
            }
        }
    }

    private int countOf(long calendarId, String syncId) throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                new String[]{CalendarContract.Events._ID},
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events._SYNC_ID + "=?",
                new String[]{Long.toString(calendarId), syncId}, null)) {
            return cursor == null ? 0 : cursor.getCount();
        }
    }
}
