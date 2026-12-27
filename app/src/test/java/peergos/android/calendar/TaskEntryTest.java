package peergos.android.calendar;

import org.junit.Assert;
import org.junit.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import peergos.server.webdav.caldav.ICal;
import peergos.server.webdav.caldav.TimeZones;

/**
 * Which tasks get an entry in the phone's tasks calendar, and when it rings. The rule is the
 * web app's own reading of a task: what it draws on its grid is what the phone shows.
 */
public class TaskEntryTest {

    private static String task(String... lines) {
        StringBuilder ics = new StringBuilder("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VTODO\r\n"
                + "UID:task-test\r\nDTSTAMP:20260101T090000Z\r\nSUMMARY:Pay the rent\r\n");
        for (String line : lines)
            ics.append(line).append("\r\n");
        return ics.append("END:VTODO\r\nEND:VCALENDAR\r\n").toString();
    }

    private static Optional<String> due(String ics) {
        return ICal.parse(ics).flatMap(EventTranslator::dueOfOpenTask).map(p -> p.value);
    }

    @Test
    public void anOpenTaskIsShownWhenItIsDue() {
        Assert.assertEquals(Optional.of("20260910T170000Z"), due(task("DUE:20260910T170000Z", "STATUS:NEEDS-ACTION")));
        Assert.assertEquals(Optional.of("20260910"), due(task("DUE;VALUE=DATE:20260910")));
        // part done is still to do
        Assert.assertEquals(Optional.of("20260910"), due(task("DUE;VALUE=DATE:20260910", "PERCENT-COMPLETE:50")));
    }

    @Test
    public void aTaskWithNoDueDateHasNowhereToGo() {
        Assert.assertEquals(Optional.empty(), due(task("STATUS:NEEDS-ACTION")));
    }

    @Test
    public void aDoneTaskIsLeftOutHoweverItSaysSo() {
        Assert.assertEquals(Optional.empty(), due(task("DUE:20260910T170000Z", "STATUS:COMPLETED")));
        Assert.assertEquals(Optional.empty(), due(task("DUE:20260910T170000Z", "COMPLETED:20260909T120000Z")));
        // Outlook writes this one alone
        Assert.assertEquals(Optional.empty(), due(task("DUE:20260910T170000Z", "PERCENT-COMPLETE:100")));
    }

    @Test
    public void anEventIsNotATask() {
        Assert.assertEquals(Optional.empty(), due("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:e\r\n"
                + "DTSTART:20260910T100000Z\r\nDUE:20260910T170000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"));
    }

    private static List<Integer> reminders(String trigger, String... lines) {
        ICal.Component calendar = ICal.parse(task(String.join("\r\n", lines), "DUE:20260910T170000Z",
                "BEGIN:VALARM\r\nACTION:DISPLAY\r\n" + trigger + "\r\nEND:VALARM")).orElseThrow();
        TimeZones zones = TimeZones.of(calendar);
        return EventTranslator.taskReminders(calendar.scheduleComponents().get(0),
                Instant.parse("2026-09-10T17:00:00Z"), zones, ZoneOffset.UTC);
    }

    @Test
    public void theReminderCountsBackFromTheDueTime() {
        // as the web app writes it: no DTSTART, and nothing saying which end it counts from
        Assert.assertEquals(List.of(30), reminders("TRIGGER:-PT30M"));
        // as RFC 5545 asks for, and "when due"
        Assert.assertEquals(List.of(30), reminders("TRIGGER;RELATED=END:-PT30M"));
        Assert.assertEquals(List.of(0), reminders("TRIGGER;RELATED=END:PT0S"));
    }

    @Test
    public void aReminderBeforeATaskStartsCountsFromItsStart() {
        Assert.assertEquals(List.of(7 * 60 + 15), reminders("TRIGGER:-PT15M", "DTSTART:20260910T100000Z"));
        Assert.assertEquals(List.of(15), reminders("TRIGGER;RELATED=END:-PT15M", "DTSTART:20260910T100000Z"));
    }

    @Test
    public void aReminderThePhoneCannotHoldIsLeftOut() {
        Assert.assertEquals(List.of(), reminders("TRIGGER;VALUE=DATE-TIME:20260910T163000Z"));
        Assert.assertEquals(List.of(), reminders("TRIGGER;RELATED=END:PT15M"));
        // a length no phone can hold, from a task someone else wrote
        Assert.assertEquals(List.of(), reminders("TRIGGER:-PT9000000000000000000S", "DTSTART:19000101T100000Z"));
    }
}
