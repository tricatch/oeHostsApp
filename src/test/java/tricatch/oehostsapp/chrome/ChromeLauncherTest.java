package tricatch.oehostsapp.chrome;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChromeLauncherTest {

    @Test
    void findsAProfileWhosePathHasSpacesOnWindows() {
        String udd = "C:\\Users\\John Doe\\oe-chrome", exe = "\"C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe\" ";
        assertTrue(ChromeLauncher.onProfile(exe + "\"--user-data-dir=C:\\Users\\John Doe\\oe-chrome\" --incognito", udd, true));
        assertTrue(ChromeLauncher.onProfile(exe + "--user-data-dir=\"c:/users/john doe/oe-chrome/\"", udd, true));
        assertFalse(ChromeLauncher.onProfile(exe + "\"--user-data-dir=C:\\Users\\John Doe\\other\"", udd, true));
        assertFalse(ChromeLauncher.onProfile(exe, udd, true));
        assertTrue(ChromeLauncher.onProfile(exe, null, true));
        assertFalse(ChromeLauncher.onProfile(exe + "--user-data-dir=C:\\x", null, true));
        assertTrue(ChromeLauncher.onProfile(exe + "--user-data-dir=C:\\x", "C:\\x", true));
    }

    @Test
    void findsAProfileWhosePathHasSpacesInPsOutput() {
        String exe = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome ";
        assertTrue(ChromeLauncher.onProfile(exe + "--user-data-dir=/Users/John Doe/oe-chrome --incognito", "/Users/John Doe/oe-chrome", false));
        assertTrue(ChromeLauncher.onProfile(exe + "--user-data-dir=/Users/John Doe/oe-chrome https://a.test/", "/Users/John Doe/oe-chrome", false));
        assertTrue(ChromeLauncher.onProfile(exe + "--user-data-dir=/Users/x/oe-chrome", "/Users/x/oe-chrome", false));
        // A path that only begins like ours is another profile.
        assertFalse(ChromeLauncher.onProfile(exe + "--user-data-dir=/Users/x/oe-chrome2", "/Users/x/oe-chrome", false));
        assertFalse(ChromeLauncher.onProfile(exe + "--user-data-dir=/Users/x/oe-chrome old", "/Users/x/oe-chrome", false));
    }
}
