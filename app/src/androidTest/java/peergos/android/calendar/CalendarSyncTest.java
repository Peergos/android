package peergos.android.calendar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.provider.CalendarContract;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import peergos.android.sync.PeergosAccount;

@RunWith(AndroidJUnit4.class)
public class CalendarSyncTest {

    private static final String USER = "androidtest-calendar-user";

    private Context context() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    @After
    public void removeAccount() {
        AccountManager manager = AccountManager.get(context());
        for (Account account : manager.getAccountsByType(PeergosAccount.TYPE))
            manager.removeAccountExplicitly(account);
    }

    @Test
    public void registersAnAccountThatSyncsCalendars() {
        Account account = PeergosAccount.ensure(context(), USER);
        assertEquals(USER, account.name);
        assertEquals(PeergosAccount.TYPE, account.type);

        assertTrue("the account should be discoverable",
                PeergosAccount.existing(context()).isPresent());
        PeergosAccount.startSyncing(account, CalendarContract.AUTHORITY);
        assertEquals(1, ContentResolver.getIsSyncable(account, CalendarContract.AUTHORITY));
        assertTrue("automatic sync should be on",
                ContentResolver.getSyncAutomatically(account, CalendarContract.AUTHORITY));
        assertTrue("a periodic sync should be scheduled", periodicSyncTakes(account));
    }

    /**
     * Android's sync manager hears of an account from a broadcast, a moment after it is added,
     * and until then drops a periodic sync asked for it, for good, as being for an account that
     * doesn't exist. Turning the calendar on just after signing in is exactly that, and signing
     * in and out a few times over first leaves the sync manager further behind. Whether it is
     * behind at the moment the sync is asked for is a matter of timing, so without the retry
     * in startSyncing this fails only some of the time; with it, it has to pass every time.
     */
    @Test
    public void aPeriodicSyncAskedForAsTheAccountAppearsStillTakes() {
        Account account = null;
        for (int i = 0; i < 3; i++) {
            PeergosAccount.ensure(context(), USER + "-other");
            account = PeergosAccount.ensure(context(), USER);
        }
        PeergosAccount.startSyncing(account, CalendarContract.AUTHORITY);
        assertTrue("a periodic sync should be scheduled", periodicSyncTakes(account));
    }

    /** The sync manager records a periodic sync asynchronously, so poll rather than read once:
     *  for as long as startSyncing keeps asking for it. */
    private static boolean periodicSyncTakes(Account account) {
        for (int i = 0; i < 300; i++) {
            if (! ContentResolver.getPeriodicSyncs(account, CalendarContract.AUTHORITY).isEmpty())
                return true;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    @Test
    public void ensureIsIdempotentAndReplacesAnotherUser() {
        PeergosAccount.ensure(context(), USER);
        PeergosAccount.ensure(context(), USER);
        assertEquals(1, AccountManager.get(context()).getAccountsByType(PeergosAccount.TYPE).length);

        // A different user signing in must not leave the previous user's calendars behind.
        PeergosAccount.ensure(context(), "someone-else");
        Account[] accounts = AccountManager.get(context()).getAccountsByType(PeergosAccount.TYPE);
        assertEquals(1, accounts.length);
        assertEquals("someone-else", accounts[0].name);
    }

    @Test
    public void mapsATimedEvent() {
        ContentValues values = translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n"
                + "UID:timed\r\nSUMMARY:Stand up\r\nLOCATION:Room 1\r\n"
                + "DTSTART:20240315T090000Z\r\nDTEND:20240315T100000Z\r\n"
                + "END:VEVENT\r\nEND:VCALENDAR\r\n");
        assertEquals("Stand up", values.getAsString(CalendarContract.Events.TITLE));
        assertEquals("Room 1", values.getAsString(CalendarContract.Events.EVENT_LOCATION));
        assertEquals(Integer.valueOf(0), values.getAsInteger(CalendarContract.Events.ALL_DAY));
        assertEquals(Long.valueOf(1710493200000L), values.getAsLong(CalendarContract.Events.DTSTART));
        assertEquals(Long.valueOf(1710496800000L), values.getAsLong(CalendarContract.Events.DTEND));
        assertTrue(values.get(CalendarContract.Events.RRULE) == null);
    }

    @Test
    public void mapsAnAllDayEventToUtcMidnight() {
        ContentValues values = translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n"
                + "UID:allday\r\nSUMMARY:Holiday\r\nDTSTART;VALUE=DATE:20240315\r\n"
                + "END:VEVENT\r\nEND:VCALENDAR\r\n");
        assertEquals(Integer.valueOf(1), values.getAsInteger(CalendarContract.Events.ALL_DAY));
        assertEquals("UTC", values.getAsString(CalendarContract.Events.EVENT_TIMEZONE));
        assertEquals(Long.valueOf(1710460800000L), values.getAsLong(CalendarContract.Events.DTSTART));
    }

    /** The contract rejects a recurring event that carries an end instead of a duration. */
    @Test
    public void mapsARecurringEventToADuration() {
        ContentValues values = translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n"
                + "UID:weekly\r\nSUMMARY:Weekly sync\r\n"
                + "DTSTART:20240315T090000Z\r\nDTEND:20240315T100000Z\r\n"
                + "RRULE:FREQ=WEEKLY\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n");
        assertEquals("FREQ=WEEKLY", values.getAsString(CalendarContract.Events.RRULE));
        assertEquals("PT60M", values.getAsString(CalendarContract.Events.DURATION));
        assertTrue("a recurring event must not also carry DTEND",
                values.get(CalendarContract.Events.DTEND) == null);
    }

    /** How the web app records one occurrence moved or deleted: an exclusion on the series. */
    @Test
    public void mapsTheOccurrencesASeriesLeavesOut() {
        ContentValues values = translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n"
                + "UID:weekly\r\nSUMMARY:Weekly sync\r\n"
                + "DTSTART;TZID=Europe/London:20240715T090000\r\nDTEND;TZID=Europe/London:20240715T100000\r\n"
                + "RRULE:FREQ=WEEKLY\r\nEXDATE;TZID=Europe/London:20240722T090000,20240729T090000\r\n"
                + "EXDATE:20240805T080000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n");
        assertEquals("20240722T080000Z,20240729T080000Z,20240805T080000Z",
                values.getAsString(CalendarContract.Events.EXDATE));
    }

    /** Written even when empty, so an exclusion removed in Peergos is removed on the phone. */
    @Test
    public void aSeriesWithNoExclusionsClearsTheColumn() {
        ContentValues values = translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n"
                + "UID:weekly\r\nDTSTART:20240315T090000Z\r\nDTEND:20240315T100000Z\r\n"
                + "RRULE:FREQ=WEEKLY\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n");
        assertTrue(values.containsKey(CalendarContract.Events.EXDATE));
        assertTrue(values.get(CalendarContract.Events.EXDATE) == null);
    }

    /** How a CalDAV client records one occurrence changed: a second VEVENT in the same file.
     *  The series is the one without a RECURRENCE-ID, whichever comes first. */
    @Test
    public void mapsAnOverrideInTheSameFile() {
        Optional<EventTranslator.Translation> translated = EventTranslator.translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"
                + "BEGIN:VEVENT\r\nUID:weekly\r\nRECURRENCE-ID:20240322T090000Z\r\nSUMMARY:Moved\r\n"
                + "DTSTART:20240322T140000Z\r\nDTEND:20240322T150000Z\r\nEND:VEVENT\r\n"
                + "BEGIN:VEVENT\r\nUID:weekly\r\nSUMMARY:Weekly sync\r\n"
                + "DTSTART:20240315T090000Z\r\nDTEND:20240315T100000Z\r\nRRULE:FREQ=WEEKLY\r\nEND:VEVENT\r\n"
                + "END:VCALENDAR\r\n", 42);
        assertTrue(translated.isPresent());
        assertEquals("Weekly sync", translated.get().values().getAsString(CalendarContract.Events.TITLE));
        assertEquals(1, translated.get().overrides().size());
        EventTranslator.Override override = translated.get().overrides().get(0);
        assertEquals(1711098000000L, override.instance());
        assertEquals("Moved", override.values().getAsString(CalendarContract.Events.TITLE));
        assertEquals(Long.valueOf(1711098000000L), override.values().getAsLong(CalendarContract.Events.ORIGINAL_INSTANCE_TIME));
        assertEquals(Long.valueOf(1711116000000L), override.values().getAsLong(CalendarContract.Events.DTSTART));
        assertEquals(Long.valueOf(1711119600000L), override.values().getAsLong(CalendarContract.Events.DTEND));
        assertTrue(override.values().get(CalendarContract.Events.RRULE) == null);
    }

    /**
     * A calendar collection also carries tasks, which CalendarContract has no table for.
     * The one with a DTSTART is the dangerous case: it would map cleanly onto an event row
     * and show up on the phone's calendar as an event.
     */
    @Test
    public void skipsTasks() {
        assertTrue(EventTranslator.translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\n"
                + "UID:milk\r\nSUMMARY:Buy milk\r\nDTSTART:20240315T090000Z\r\nDUE:20240315T170000Z\r\n"
                + "END:VTODO\r\nEND:VCALENDAR\r\n", 1).isEmpty());
        assertTrue(EventTranslator.translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\n"
                + "UID:someday\r\nSUMMARY:Someday\r\nEND:VTODO\r\nEND:VCALENDAR\r\n", 1).isEmpty());
    }

    /** In the tasks calendar a task is an entry at the time it is due: of no length, and leaving that time free. */
    @Test
    public void mapsATaskToAnEntryWhenItIsDue() {
        Optional<EventTranslator.Translation> timed = EventTranslator.translateTask(task(
                "DESCRIPTION:To the landlord\r\nDUE:20240315T170000Z\r\nBEGIN:VALARM\r\nACTION:DISPLAY\r\n"
                        + "TRIGGER:-PT30M\r\nEND:VALARM\r\n"), 42, ZoneOffset.UTC);
        assertTrue(timed.isPresent());
        ContentValues values = timed.get().values();
        assertEquals(Long.valueOf(42), values.getAsLong(CalendarContract.Events.CALENDAR_ID));
        assertEquals("Pay the rent", values.getAsString(CalendarContract.Events.TITLE));
        assertEquals("To the landlord", values.getAsString(CalendarContract.Events.DESCRIPTION));
        assertEquals(Long.valueOf(1710522000000L), values.getAsLong(CalendarContract.Events.DTSTART));
        assertEquals(Long.valueOf(1710522000000L), values.getAsLong(CalendarContract.Events.DTEND));
        assertEquals(Integer.valueOf(0), values.getAsInteger(CalendarContract.Events.ALL_DAY));
        assertEquals(Integer.valueOf(CalendarContract.Events.AVAILABILITY_FREE),
                values.getAsInteger(CalendarContract.Events.AVAILABILITY));
        assertEquals(Integer.valueOf(1), values.getAsInteger(CalendarContract.Events.HAS_ALARM));
        assertEquals(List.of(30), timed.get().reminders());

        ContentValues day = EventTranslator.translateTask(task("DUE;VALUE=DATE:20240315\r\n"), 42, ZoneOffset.UTC)
                .orElseThrow().values();
        assertEquals(Integer.valueOf(1), day.getAsInteger(CalendarContract.Events.ALL_DAY));
        assertEquals("UTC", day.getAsString(CalendarContract.Events.EVENT_TIMEZONE));
        assertEquals(Long.valueOf(1710460800000L), day.getAsLong(CalendarContract.Events.DTSTART));
        assertEquals(Long.valueOf(1710547200000L), day.getAsLong(CalendarContract.Events.DTEND));
        assertEquals(Integer.valueOf(0), day.getAsInteger(CalendarContract.Events.HAS_ALARM));
    }

    private static String task(String lines) {
        return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\nUID:rent\r\nSUMMARY:Pay the rent\r\n"
                + lines + "END:VTODO\r\nEND:VCALENDAR\r\n";
    }

    @Test
    public void skipsAnObjectWithNoStart() {
        assertTrue(EventTranslator.translate("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n"
                + "UID:nostart\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n", 1).isEmpty());
        assertTrue(EventTranslator.translate("not a calendar at all", 1).isEmpty());
    }

    private static ContentValues translate(String ics) {
        Optional<EventTranslator.Translation> translated = EventTranslator.translate(ics, 42);
        assertTrue("should have produced a row", translated.isPresent());
        ContentValues values = translated.get().values();
        assertEquals(Long.valueOf(42), values.getAsLong(CalendarContract.Events.CALENDAR_ID));
        return values;
    }
}
