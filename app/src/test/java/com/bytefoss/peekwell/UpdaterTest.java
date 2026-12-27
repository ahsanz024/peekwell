package com.bytefoss.peekwell;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UpdaterTest {
    @Test
    public void versionsCompareNumberByNumber() {
        assertTrue(Updater.isNewer("1.10.0", "1.9.0")); // not as text, where "1.10" sorts first
        assertTrue(Updater.isNewer("1.9.1", "1.9.0"));
        assertTrue(Updater.isNewer("2.0", "1.99.99"));
        assertTrue(Updater.isNewer("1.9.0.1", "1.9.0"));
        assertFalse(Updater.isNewer("1.9.0", "1.9.0"));
        assertFalse(Updater.isNewer("1.9", "1.9.0"));
        assertFalse(Updater.isNewer("1.8.1", "1.9.0"));
        assertFalse(Updater.isNewer("1.9.0-beta", "1.9.0"));
    }

    @Test
    public void readsTheReleaseAndItsApk() {
        String json = "{\"tag_name\": \"v1.10.0\", \"draft\": false, \"prerelease\": false, \"assets\": ["
            + "{\"name\": \"notes.txt\", \"browser_download_url\": \"https://github.com/x/notes.txt\", \"size\": 10},"
            + "{\"name\": \"peekwell-1.10.0.apk\", \"browser_download_url\": "
            + "\"https://github.com/ahsanz024/peekwell/releases/download/v1.10.0/peekwell-1.10.0.apk\", \"size\": 21000000}]}";
        Updater.Release release = Updater.parseRelease(json);
        assertEquals("1.10.0", release.getVersion());
        assertEquals("https://github.com/ahsanz024/peekwell/releases/download/v1.10.0/peekwell-1.10.0.apk", release.getApkUrl());
        assertEquals(21000000L, release.getSize());
    }

    @Test
    public void skipsWhatIsntAPublishedApk() {
        String apk = "\"assets\": [{\"name\": \"p.apk\", \"browser_download_url\": \"https://github.com/p.apk\", \"size\": 1}]";
        assertNull(Updater.parseRelease("{}")); // GitHub's 404: no release yet
        assertNull(Updater.parseRelease("{\"tag_name\": \"v2.0\", \"draft\": true, " + apk + "}"));
        assertNull(Updater.parseRelease("{\"tag_name\": \"v2.0\", \"prerelease\": true, " + apk + "}"));
        assertNull(Updater.parseRelease("{\"tag_name\": \"v2.0\", \"assets\": []}"));
        assertNull(Updater.parseRelease("{\"tag_name\": \"v2.0\", \"assets\": [{\"name\": \"p.apk\", "
            + "\"browser_download_url\": \"http://github.com/p.apk\"}]}")); // never over plain http
    }
}
