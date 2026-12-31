package peergos.android.calendar;

import android.accounts.Account;
import android.content.ContentProviderClient;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.TransactionTooLargeException;
import android.provider.CalendarContract;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import peergos.server.webdav.caldav.AppDataStore;
import peergos.server.webdav.caldav.CalendarStore;

/**
 * Keeps the Peergos calendars and CalendarContract in step.
 *
 * Each pass uploads local edits first and then reconciles against Peergos, so the download
 * half sees whatever the upload half just wrote — and restores anything the upload half
 * decided it had lost, which is how a conflicted event gets its remote version back while
 * the local edit survives alongside it as a new event.
 *
 * Events are keyed by _SYNC_ID, which holds the Peergos member name (the .ics file name).
 * That is the same key the CalDAV bridge uses as an href, and it survives an event moving
 * between month shards, which its path does not.
 */
public class CalendarMirror {

    private static final String TAG = "PeergosCalendar";

    /**
     * Stored in SYNC_DATA2 of every series and event row this version writes, last of all. A
     * row without it was written before exclusions, added dates, attendees, colours,
     * availability and privacy were mirrored, or by a pass stopped part way, so those columns
     * and its reminders say nothing about the file and an upload must not write them back.
     * Not 2, which the version before gave to a row whose pass was stopped, too.
     */
    static final String FORMAT = "3";

    /** Between a file's name and the occurrence an override in it replaces. */
    static final String OVERRIDE_SEPARATOR = "#";

    /**
     * Leaves out a row with a change made on the phone and not uploaded yet: one made since
     * this pass uploaded, or that would not upload. The next pass tries that first.
     */
    static final String UNEDITED = " AND " + CalendarContract.Events.DIRTY + " IS NOT 1";

    /**
     * The _SYNC_ID of the calendar the tasks are shown in, which no directory can be named.
     * CalendarContract has no table for a task, so one with a due date is an entry there, at
     * the time it is due: read-only, since an entry changed on the phone has no way back
     * into a task.
     */
    static final String TASKS_CALENDAR = "/" + CalendarStore.TASKS_DIR;

    private final ContentProviderClient provider;
    private final Account account;
    private final CalendarStore store;

    public CalendarMirror(ContentProviderClient provider, Account account, CalendarStore store) {
        this.provider = provider;
        this.account = account;
        this.store = store;
    }

    /**
     * Only one pass at a time. The framework will not run two syncs for the same account
     * and authority at once, but a manual pass can overlap one it scheduled, and two
     * passes interleaved insert every event twice: each reads the device state before the
     * other has written its half.
     */
    private static final Object passLock = new Object();

    /** @return the number of events added, updated or removed. */
    public int sync() throws Exception {
        synchronized (passLock) {
            return runPass();
        }
    }

    private int runPass() throws Exception {
        ensurePalette();
        Map<String, Long> existing = existingCalendars();
        Set<String> wanted = new HashSet<>();
        int changes = 0;
        List<AppDataStore.ObjectRef> tasks = new ArrayList<>();
        Set<String> taskNames = new HashSet<>();
        for (AppDataStore.CollectionInfo info : store.listCollections()) {
            wanted.add(info.directory);
            long calendarId = existing.containsKey(info.directory)
                    ? updateCalendar(existing.get(info.directory), info)
                    : insertCalendar(info);
            if (calendarId < 0) {
                Log.w(TAG, "The provider would not take calendar " + info.directory);
                continue;
            }
            changes += new CalendarUploader(provider, account, store).upload(calendarId, info.directory);
            // Tasks share the calendar collection. The shard says which they are without reading the file.
            Map<Boolean, List<AppDataStore.ObjectRef>> objects = store.listObjects(info.directory).stream()
                    .collect(Collectors.partitioningBy(o -> o.shard.equals(CalendarStore.TASKS_DIR)));
            changes += syncEvents(calendarId, objects.get(false), false);
            // an entry is known by its file's name: of two calendars' tasks with one name, the first
            objects.get(true).stream().filter(o -> taskNames.add(o.name)).forEach(tasks::add);
        }
        long tasksCalendar = tasks.isEmpty() ? -1 : tasksCalendar(existing);
        if (tasksCalendar >= 0) {
            wanted.add(TASKS_CALENDAR);
            // Nothing another app writes there goes back to Peergos: it is removed, and the
            // pass that follows puts back whatever entry it had changed or deleted.
            changes += provider.delete(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                    CalendarContract.Events.CALENDAR_ID + "=? AND (" + CalendarContract.Events.DIRTY + "=1 OR "
                            + CalendarContract.Events.DELETED + "=1)",
                    new String[]{Long.toString(tasksCalendar)});
            changes += syncEvents(tasksCalendar, tasks, true);
        }
        for (Map.Entry<String, Long> gone : existing.entrySet()) {
            if (! wanted.contains(gone.getKey())) {
                provider.delete(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                        CalendarContract.Calendars._ID + "=?",
                        new String[]{Long.toString(gone.getValue())});
                changes++;
            }
        }
        return changes;
    }

    private Map<String, Long> existingCalendars() throws Exception {
        Map<String, Long> byDirectory = new HashMap<>();
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                new String[]{CalendarContract.Calendars._ID, CalendarContract.Calendars._SYNC_ID},
                CalendarContract.Calendars.ACCOUNT_NAME + "=? AND "
                        + CalendarContract.Calendars.ACCOUNT_TYPE + "=?",
                new String[]{account.name, account.type}, null)) {
            while (cursor != null && cursor.moveToNext()) {
                if (! cursor.isNull(1))
                    byDirectory.put(cursor.getString(1), cursor.getLong(0));
            }
        }
        return byDirectory;
    }

    /** @return the new calendar's row id, or -1 if the provider refused the insert. */
    private long insertCalendar(AppDataStore.CollectionInfo info) throws Exception {
        Uri inserted = provider.insert(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI),
                calendarValues(info));
        return inserted == null ? -1 : ContentUris.parseId(inserted);
    }

    private long updateCalendar(long id, AppDataStore.CollectionInfo info) throws Exception {
        ContentValues values = calendarValues(info);
        values.remove(CalendarContract.Calendars.VISIBLE); // hiding it on the phone lasts
        provider.update(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI), values,
                CalendarContract.Calendars._ID + "=?", new String[]{Long.toString(id)});
        return id;
    }

    /** @return the row id of the tasks calendar, made when there is first a task, or -1 if the
     *  provider refused it. Written once and then left, so that hiding it on the phone lasts. */
    private long tasksCalendar(Map<String, Long> existing) throws Exception {
        if (existing.containsKey(TASKS_CALENDAR))
            return existing.get(TASKS_CALENDAR);
        ContentValues values = calendarValues(
                new AppDataStore.CollectionInfo(TASKS_CALENDAR, "Peergos tasks", "#708090", false));
        values.put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_READ);
        Uri inserted = provider.insert(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI), values);
        return inserted == null ? -1 : ContentUris.parseId(inserted);
    }

    private ContentValues calendarValues(AppDataStore.CollectionInfo info) {
        ContentValues values = new ContentValues();
        values.put(CalendarContract.Calendars._SYNC_ID, info.directory);
        values.put(CalendarContract.Calendars.ACCOUNT_NAME, account.name);
        values.put(CalendarContract.Calendars.ACCOUNT_TYPE, account.type);
        values.put(CalendarContract.Calendars.OWNER_ACCOUNT, account.name);
        values.put(CalendarContract.Calendars.NAME, info.directory);
        values.put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, info.name);
        values.put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                CalendarContract.Calendars.CAL_ACCESS_EDITOR);
        values.put(CalendarContract.Calendars.SYNC_EVENTS, 1);
        values.put(CalendarContract.Calendars.VISIBLE, 1);
        values.put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, "UTC");
        parseColour(info.colour).ifPresent(c -> values.put(CalendarContract.Calendars.CALENDAR_COLOR, c));
        return values;
    }

    /**
     * Events are compared by ETag, which is the Peergos content hash: unchanged events cost
     * a listing and nothing more, and in particular are never re-downloaded.
     *
     * The one exception is a row an earlier version of the mirror wrote, which
     * {@link #FORMAT} tells apart: it is missing what that version did not map, so it is
     * read again once.
     *
     * A task with no entry has no row to keep its ETag in, and is read again each pass. Up to
     * about 4 KB a file is stored inside its own listing entry, so that asks the server nothing.
     */
    private int syncEvents(long calendarId, List<AppDataStore.ObjectRef> objects, boolean tasks) throws Exception {
        Map<String, String> onDevice = existingEvents(calendarId);
        Set<String> seen = new HashSet<>();
        int changes = 0;
        store.readAll(objects.stream()
                .filter(o -> ! o.etag().equals(onDevice.get(o.name)))
                .collect(Collectors.toList()));
        for (AppDataStore.ObjectRef object : objects) {
            seen.add(object.name);
            String etag = object.etag();
            if (etag.equals(onDevice.get(object.name)))
                continue;
            String ics = new String(store.read(object), StandardCharsets.UTF_8);
            Optional<EventTranslator.Translation> translated = Optional.empty();
            try {
                translated = tasks
                        ? EventTranslator.translateTask(ics, calendarId, ZoneId.systemDefault())
                        : EventTranslator.translate(ics, calendarId);
            } catch (RuntimeException e) {
                Log.w(TAG, "Can't read " + object.shard + "/" + object.name, e);
            }
            if (translated.isEmpty()) {
                // a task that is done, or has lost its date, leaves the calendar
                if (tasks)
                    seen.remove(object.name);
                else
                    Log.w(TAG, "Skipping " + object.shard + "/" + object.name + ": no usable start date");
                continue;
            }
            ContentValues values = translated.get().values();
            values.put(CalendarContract.Events._SYNC_ID, object.name);
            values.put(CalendarContract.Events.SYNC_DATA1, etag);
            values.putNull(CalendarContract.Events.SYNC_DATA2);
            boolean known = onDevice.containsKey(object.name);
            long eventId;
            try {
                if (known) {
                    int updated = provider.update(asSyncAdapter(CalendarContract.Events.CONTENT_URI), values,
                            CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events._SYNC_ID + "=?" + UNEDITED,
                            new String[]{Long.toString(calendarId), object.name});
                    if (updated == 0)
                        continue;
                    // after the update, which the provider may refuse
                    deleteOverrides(calendarId, object.name, object.shard.equals(CalendarStore.SHARED_DIR) ? "" : UNEDITED);
                    eventId = eventIdOf(calendarId, object.name);
                } else {
                    Uri inserted = provider.insert(asSyncAdapter(CalendarContract.Events.CONTENT_URI), values);
                    eventId = inserted == null ? -1 : ContentUris.parseId(inserted);
                }
                if (eventId >= 0) {
                    syncReminders(eventId, translated.get().reminders(), known);
                    syncAttendees(eventId, translated.get().attendees(), known);
                    insertOverrides(eventId, object.name, etag, translated.get().overrides());
                    // Last, so that an entry whose pass was stopped before its reminder went in is read again.
                    ContentValues complete = new ContentValues();
                    complete.put(CalendarContract.Events.SYNC_DATA2, FORMAT);
                    provider.update(asSyncAdapter(CalendarContract.Events.CONTENT_URI), complete,
                            CalendarContract.Events._ID + "=?", new String[]{Long.toString(eventId)});
                }
            } catch (IllegalArgumentException | TransactionTooLargeException e) {
                // a rule the provider can't read, or more text than one call holds: the rest still sync
                Log.w(TAG, "Skipping " + object.shard + "/" + object.name, e);
                continue;
            }
            // so a name appearing twice in one listing updates rather than inserting again
            onDevice.put(object.name, etag);
            changes++;
        }
        List<String> removed = new ArrayList<>();
        for (String name : onDevice.keySet()) {
            if (! seen.contains(name))
                removed.add(name);
        }
        for (String name : removed) {
            deleteOverrides(calendarId, name, UNEDITED);
            provider.delete(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                    CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events._SYNC_ID + "=?" + UNEDITED,
                    new String[]{Long.toString(calendarId), name});
            changes++;
        }
        return changes;
    }

    /**
     * Occurrences a CalDAV client overrode inside the series' own file, as exception rows of
     * the series. Each is named after the file and the occurrence it replaces, which keeps
     * it apart from every file name in the listing.
     */
    private void insertOverrides(long seriesId, String name, String etag,
                                 List<EventTranslator.Override> overrides) throws Exception {
        for (EventTranslator.Override override : overrides) {
            ContentValues values = override.values();
            values.put(CalendarContract.Events._SYNC_ID, name + OVERRIDE_SEPARATOR + override.instance());
            values.put(CalendarContract.Events.ORIGINAL_SYNC_ID, name);
            values.put(CalendarContract.Events.ORIGINAL_ID, seriesId);
            values.put(CalendarContract.Events.SYNC_DATA1, etag);
            try {
                Uri inserted = provider.insert(asSyncAdapter(CalendarContract.Events.CONTENT_URI), values);
                if (inserted != null) {
                    syncReminders(ContentUris.parseId(inserted), override.reminders(), false);
                    syncAttendees(ContentUris.parseId(inserted), override.attendees(), false);
                }
            } catch (IllegalArgumentException | TransactionTooLargeException e) {
                Log.w(TAG, "Skipping an occurrence of " + name, e);
            }
        }
    }

    /** The event's attendees, rewritten wholesale like its reminder. */
    private void syncAttendees(long eventId, List<EventTranslator.Attendee> attendees, boolean known) throws Exception {
        if (known)
            provider.delete(asSyncAdapter(CalendarContract.Attendees.CONTENT_URI),
                    CalendarContract.Attendees.EVENT_ID + "=?", new String[]{Long.toString(eventId)});
        for (EventTranslator.Attendee attendee : attendees) {
            ContentValues values = new ContentValues();
            values.put(CalendarContract.Attendees.EVENT_ID, eventId);
            values.put(CalendarContract.Attendees.ATTENDEE_EMAIL, attendee.email());
            values.put(CalendarContract.Attendees.ATTENDEE_NAME, attendee.name());
            values.put(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP, attendee.relationship());
            values.put(CalendarContract.Attendees.ATTENDEE_TYPE, attendee.type());
            values.put(CalendarContract.Attendees.ATTENDEE_STATUS, attendee.status());
            provider.insert(asSyncAdapter(CalendarContract.Attendees.CONTENT_URI), values);
        }
    }

    /**
     * The event colours a calendar app offers for this account, which have to be listed
     * before an event can name one by key. Only what is missing is added, so a pass costs a
     * query once they are all there.
     */
    private void ensurePalette() throws Exception {
        Set<String> listed = new HashSet<>();
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Colors.CONTENT_URI),
                new String[]{CalendarContract.Colors.COLOR_KEY},
                CalendarContract.Colors.ACCOUNT_NAME + "=? AND " + CalendarContract.Colors.ACCOUNT_TYPE + "=? AND "
                        + CalendarContract.Colors.COLOR_TYPE + "=?",
                new String[]{account.name, account.type, Integer.toString(CalendarContract.Colors.TYPE_EVENT)}, null)) {
            while (cursor != null && cursor.moveToNext())
                listed.add(cursor.getString(0));
        }
        for (String key : Colours.PALETTE) {
            if (listed.contains(key))
                continue;
            ContentValues values = new ContentValues();
            values.put(CalendarContract.Colors.ACCOUNT_NAME, account.name);
            values.put(CalendarContract.Colors.ACCOUNT_TYPE, account.type);
            values.put(CalendarContract.Colors.COLOR_TYPE, CalendarContract.Colors.TYPE_EVENT);
            values.put(CalendarContract.Colors.COLOR_KEY, key);
            values.put(CalendarContract.Colors.COLOR, Colours.parse(key).orElseThrow());
            provider.insert(asSyncAdapter(CalendarContract.Colors.CONTENT_URI), values);
        }
    }

    /** The overrides last read from this file. An exception made on the phone and not yet
     *  uploaded has no _SYNC_ID, and stays.
     *  @param which {@link #UNEDITED}, so that one changed again on the phone stays for the next
     *               upload; "" for a shared entry, where that never goes through and it would show twice */
    private void deleteOverrides(long calendarId, String name, String which) throws Exception {
        provider.delete(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events.ORIGINAL_SYNC_ID
                        + "=? AND " + CalendarContract.Events._SYNC_ID + " IS NOT NULL" + which,
                new String[]{Long.toString(calendarId), name});
    }

    /**
     * The event's alarm, as the one row the contract models: minutes before the start,
     * shown by whatever the user's calendar app is. Rewritten wholesale rather than
     * merged, so an alarm removed in Peergos stops ringing here too.
     */
    private void syncReminders(long eventId, List<Integer> reminders, boolean known) throws Exception {
        // A row inserted a moment ago has no reminders to clear.
        if (known)
            provider.delete(asSyncAdapter(CalendarContract.Reminders.CONTENT_URI),
                    CalendarContract.Reminders.EVENT_ID + "=?", new String[]{Long.toString(eventId)});
        for (int minutes : reminders) {
            ContentValues values = new ContentValues();
            values.put(CalendarContract.Reminders.EVENT_ID, eventId);
            values.put(CalendarContract.Reminders.MINUTES, minutes);
            values.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
            provider.insert(asSyncAdapter(CalendarContract.Reminders.CONTENT_URI), values);
        }
    }

    /** The row id of an event we have already written, or -1 if it has gone. */
    private long eventIdOf(long calendarId, String name) throws Exception {
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                new String[]{CalendarContract.Events._ID},
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events._SYNC_ID + "=?",
                new String[]{Long.toString(calendarId), name}, null)) {
            return cursor != null && cursor.moveToFirst() ? cursor.getLong(0) : -1;
        }
    }

    /** Member name to the ETag we stored when we last wrote it, or "" if that was in an
     *  older format. Exception rows are not members: they come and go with their series. */
    private Map<String, String> existingEvents(long calendarId) throws Exception {
        Map<String, String> byName = new HashMap<>();
        try (Cursor cursor = provider.query(asSyncAdapter(CalendarContract.Events.CONTENT_URI),
                new String[]{CalendarContract.Events._SYNC_ID, CalendarContract.Events.SYNC_DATA1,
                        CalendarContract.Events.SYNC_DATA2},
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events.ORIGINAL_SYNC_ID + " IS NULL",
                new String[]{Long.toString(calendarId)}, null)) {
            while (cursor != null && cursor.moveToNext()) {
                if (cursor.isNull(0))
                    continue;
                boolean current = FORMAT.equals(cursor.getString(2)) && ! cursor.isNull(1);
                byName.put(cursor.getString(0), current ? cursor.getString(1) : "");
            }
        }
        return byName;
    }

    private static Optional<Integer> parseColour(String colour) {
        if (colour == null || ! colour.startsWith("#") || colour.length() != 7)
            return Optional.empty();
        try {
            return Optional.of(0xff000000 | Integer.parseInt(colour.substring(1), 16));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private Uri asSyncAdapter(Uri uri) {
        return ProviderUris.asSyncAdapter(uri, account);
    }
}
