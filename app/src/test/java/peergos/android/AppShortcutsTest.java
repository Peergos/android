package peergos.android;

import org.junit.Test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** What a home screen shortcut to an app carries, and what MainActivity makes of it. */
public class AppShortcutsTest {

    @Test
    public void appNamesAreThoseTheWebUiInstallsAndCopiesOfTemplateApps() {
        for (String name : new String[]{"notes", "Todo-2", "a_b", "x", "todo!3f2a1b4c-5d6e", "a".repeat(64) + "!3f2a1b4c-5d6e",
                "a".repeat(128)})
            assertTrue(name, AppShortcuts.isAppName(name));
        for (String name : new String[]{null, "", "null\u0000", "-notes", "!notes", "../notes", "a/b", "a b", "a\"b", "a\\b",
                "a%22b", "a.b", "a$&b", "notes\t", "nötes", "a".repeat(129)})
            assertFalse(String.valueOf(name), AppShortcuts.isAppName(name));
    }

    @Test
    public void theLinkOpensTheLauncherOnTheApp() throws Exception {
        String fragment = AppShortcuts.fragment("todo!3f2a1b4c-5d6e");
        assertTrue(fragment.startsWith("#"));
        assertTrue("only letters, digits, _, - and escapes: " + fragment, fragment.substring(1).matches("[A-Za-z0-9_%-]+"));
        assertEquals("{\"app\":\"Launcher\",\"args\":{\"launch\":\"todo!3f2a1b4c-5d6e\"}}",
                URLDecoder.decode(fragment.substring(1), StandardCharsets.UTF_8.name()));
    }

    @Test(expected = IllegalArgumentException.class)
    public void noLinkForANameThatCouldBreakOutOfTheJson() {
        AppShortcuts.fragment("x\",\"app\":\"Drive");
    }

    @Test
    public void onlyOurOwnShortcutsOpenAnApp() {
        String ours = "peergos.android";
        assertTrue(AppShortcuts.throughAlias(ours, ours, AppShortcuts.ALIAS));
        // another app on the phone can start MainActivity, which is exported, but not the alias
        assertFalse(AppShortcuts.throughAlias(ours, ours, "peergos.android.MainActivity"));
        assertFalse(AppShortcuts.throughAlias(ours, "other.app", AppShortcuts.ALIAS));
        assertFalse(AppShortcuts.throughAlias(ours, null, AppShortcuts.ALIAS));
        assertFalse(AppShortcuts.throughAlias(ours, ours, null));
        assertFalse(AppShortcuts.throughAlias(null, null, AppShortcuts.ALIAS));
        // the test build's package, with the same classes
        assertTrue(AppShortcuts.throughAlias("peergos.android.test", "peergos.android.test", AppShortcuts.ALIAS));

        assertEquals(AppShortcuts.fragment("notes"), AppShortcuts.linkFragment(false, "notes"));
        // Recents starting the app again from nothing, with the intent it was first started with
        assertEquals("", AppShortcuts.linkFragment(true, "notes"));
        // a name the page couldn't have sent opens nothing
        assertEquals("", AppShortcuts.linkFragment(false, "../x"));
        assertEquals("", AppShortcuts.linkFragment(false, null));
    }

    @Test
    public void theLabelIsTheAppsTitle() {
        assertEquals("My Notes", AppShortcuts.label("  My Notes ", "notes"));
        assertEquals("[ann] Todo", AppShortcuts.label("[ann] Todo", "todo!3f2a1b4c-5d6e"));
        assertEquals("notes", AppShortcuts.label(null, "notes"));
        assertEquals("notes", AppShortcuts.label(" \t ", "notes"));
        // no control characters, and nothing to turn it round
        assertEquals("evil.apk", AppShortcuts.label("evil\u202E.apk\u0000", "notes"));
        assertEquals("ab", AppShortcuts.label("a\u2066\u200Fb\u061C", "notes"));
        // nor anything that shows as nothing, or as a blank, or breaks the line
        assertEquals("ab", AppShortcuts.label("a\u200B\u2060\uFEFF\u00AD\u2028\u2029\u3164\uFFA0b", "notes"));
        assertEquals("notes", AppShortcuts.label("\u200B\u3164\u115F\u1160\uDB40\uDC01\u2063\u3000\u00A0", "notes"));
        assertEquals("notes", AppShortcuts.label("\u200D\u200C", "notes"));
        // but joiners stay, as emoji and some scripts need them
        String family = "\uD83D\uDC69\u200D\uD83D\uDC67";
        assertEquals(family + " notes", AppShortcuts.label(family + " notes", "notes"));
        String persian = "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645";
        assertEquals(persian, AppShortcuts.label(persian, "x"));
        // and so do the tags the flag of a region is made of
        String scotland = "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC73\uDB40\uDC63\uDB40\uDC74\uDB40\uDC7F";
        assertEquals(scotland + " Notes", AppShortcuts.label(scotland + " Notes", "x"));
        assertEquals(64, AppShortcuts.label("n".repeat(300), "notes").length());
        // cut by characters, never through one
        String faces = "\uD83D\uDE00".repeat(70);
        String cut = AppShortcuts.label(faces, "notes");
        assertEquals(64, cut.codePointCount(0, cut.length()));
        assertTrue(faces.startsWith(cut));
    }

    @Test
    public void theIconIsAnImageInADataUrl() {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0, 0, 13};
        byte[] jpeg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16};
        byte[] webp = {'R', 'I', 'F', 'F', 40, 0, 0, 0, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '};
        byte[] gif = {'G', 'I', 'F', '8', '9', 'a', 1, 0, 1, 0};
        byte[] bmp = {'B', 'M', 70, 0, 0, 0, 0, 0, 0, 0};
        String data = Base64.getEncoder().encodeToString(png);
        assertArrayEquals(png, AppShortcuts.iconData("data:image/png;base64," + data));
        assertArrayEquals(jpeg, AppShortcuts.iconData("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg)));
        assertArrayEquals(webp, AppShortcuts.iconData("data:image/webp;base64," + Base64.getEncoder().encodeToString(webp)));
        // only the type it says it is: the decoder would read any format it knows by its first bytes
        assertNull(AppShortcuts.iconData("data:image/jpeg;base64," + data));
        assertNull(AppShortcuts.iconData("data:image/webp;base64," + data));
        for (byte[] other : new byte[][]{gif, bmp, {(byte) 0x89, 'P', 'N', 'G'}, {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E'}})
            for (String type : new String[]{"png", "jpeg", "webp"})
                assertNull(type, AppShortcuts.iconData("data:image/" + type + ";base64," + Base64.getEncoder().encodeToString(other)));
        assertNull(AppShortcuts.iconData(null));
        assertNull(AppShortcuts.iconData(""));
        assertNull(AppShortcuts.iconData("data:image/svg+xml;base64," + data));
        assertNull(AppShortcuts.iconData("data:text/html;base64," + data));
        assertNull(AppShortcuts.iconData("http://localhost:7777/icon.png"));
        assertNull(AppShortcuts.iconData("file:///data/data/peergos.android/files/x.png"));
        assertNull(AppShortcuts.iconData("data:image/png;base64,***"));
        assertNull(AppShortcuts.iconData("data:image/png;base64,A"));
        assertNull(AppShortcuts.iconData("data:image/png;base64," + "A".repeat(1024 * 1024)));
    }

    @Test
    public void theIconIsReadAtNoMoreThanTwiceTheSizeItIsShownAt() {
        assertEquals(1, AppShortcuts.sampleSize(192, 192, 252, 252));
        assertEquals(1, AppShortcuts.sampleSize(504, 504, 252, 252));
        assertEquals(2, AppShortcuts.sampleSize(505, 300, 252, 252));
        assertEquals(2, AppShortcuts.sampleSize(1007, 1007, 252, 252));
        assertEquals(16, AppShortcuts.sampleSize(4096, 4096, 252, 252));
        for (int side = 1; side <= 4096; side += 7) {
            int sample = AppShortcuts.sampleSize(side, side, 252, 252);
            assertTrue(side + " read at " + side / sample, side / sample <= 504);
        }
        // nothing any icon is, so it isn't read at all
        assertEquals(0, AppShortcuts.sampleSize(4097, 10, 252, 252));
        assertEquals(0, AppShortcuts.sampleSize(30_000, 30_000, 252, 252));
        assertEquals(0, AppShortcuts.sampleSize(0, 10, 252, 252));
        assertEquals(0, AppShortcuts.sampleSize(-1, -1, 252, 252));
    }

    @Test
    public void aViewsShortcutOpensThatView() throws Exception {
        assertEquals("{\"app\":\"Calendar\"}", URLDecoder.decode(AppShortcuts.viewFragment("Calendar").substring(1), "UTF-8"));
        assertEquals("{\"app\":\"AddressBook\"}", URLDecoder.decode(AppShortcuts.viewFragment("AddressBook").substring(1), "UTF-8"));
        for (String view : AppShortcuts.VIEWS) {
            assertEquals(AppShortcuts.viewFragment(view), AppShortcuts.viewLinkFragment(false, view));
            // Recents starting the app again from nothing
            assertEquals("", AppShortcuts.viewLinkFragment(true, view));
        }
        // only those two views: not another, nor anything that could break out of the JSON
        for (String other : new String[]{null, "", "calendar", "Drive", "Launcher", "Calendar\"", "Calendar\",\"path\":\"/x"})
            assertEquals(String.valueOf(other), "", AppShortcuts.viewLinkFragment(false, other));
        // an installed app called Calendar keeps a shortcut of its own
        assertNotEquals(AppShortcuts.shortcutId("Calendar"), AppShortcuts.viewShortcutId("Calendar"));
    }
}
