package com.limelight.tuning;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;
import androidx.test.core.app.ApplicationProvider;

import com.limelight.profiles.ProfilesManager;
import com.limelight.profiles.SettingsProfile;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Config(sdk = {33}, shadows = {com.limelight.shadows.ShadowMoonBridge.class, com.limelight.shadows.ShadowGameManager.class})
@RunWith(RobolectricTestRunner.class)
public class TuningApplierTest {
    private Context ctx;
    private SharedPreferences prefs;
    private ProfilesManager pm;

    @Before
    public void setUp() {
        ctx = ApplicationProvider.getApplicationContext();
        prefs = PreferenceManager.getDefaultSharedPreferences(ctx);
        prefs.edit().clear().commit();
        pm = ProfilesManager.getInstance();
        pm.load(ctx);
        for (SettingsProfile p : pm.getProfiles()) {
            pm.delete(p.getUuid());
        }
        pm.setActive(null);
        new File(ctx.getFilesDir(), TuningApplier.BACKUP_FILE).delete();
    }

    private TuningApplier.ApplyResult apply(String json) throws Exception {
        return TuningApplier.apply(ctx, new JSONObject(json));
    }

    private SettingsProfile profile(String name) {
        for (SettingsProfile p : pm.getProfiles()) {
            if (p.getName().equals(name)) {
                return p;
            }
        }
        return null;
    }

    private String backupText() throws Exception {
        return new String(Files.readAllBytes(new File(ctx.getFilesDir(), TuningApplier.BACKUP_FILE).toPath()), "UTF-8");
    }

    @Test
    public void globalValuesAreCoercedToTheStoredType() throws Exception {
        prefs.edit().putInt("i", 1).putString("s", "x").putBoolean("b", false).commit();
        TuningApplier.ApplyResult r = apply("{\"global\":{\"i\":\"60\",\"s\":120,\"b\":\"true\"}}");
        assertTrue(r.ok);
        assertTrue(r.changed);
        assertEquals(60, prefs.getInt("i", 0));
        assertEquals("120", prefs.getString("s", null));
        assertTrue(prefs.getBoolean("b", false));
    }

    @Test
    public void unknownKeysUseTheJsonType() throws Exception {
        apply("{\"global\":{\"n1\":5,\"n2\":0.5,\"n3\":\"text\",\"n4\":true,\"n5\":[\"a\",\"b\"]}}");
        assertEquals(5, prefs.getInt("n1", 0));
        assertEquals(0.5f, prefs.getFloat("n2", 0), 0);
        assertEquals("text", prefs.getString("n3", null));
        assertTrue(prefs.getBoolean("n4", false));
        assertEquals(new HashSet<>(Arrays.asList("a", "b")), prefs.getStringSet("n5", null));
    }

    @Test
    public void nullRemovesTheKey() throws Exception {
        prefs.edit().putInt("i", 1).commit();
        TuningApplier.ApplyResult r = apply("{\"global\":{\"i\":null}}");
        assertTrue(r.applied.contains("i"));
        assertFalse(prefs.contains("i"));
    }

    @Test
    public void badValuesAreRejectedAndTheRestStillApplies() throws Exception {
        prefs.edit().putInt("i", 1).putInt("j", 1).putString("s", "x").commit();
        TuningApplier.ApplyResult r = apply(
                "{\"global\":{\"i\":\"abc\",\"o\":{\"a\":1},\"s\":[1,2],\"j\":7}}");
        assertFalse(r.ok);
        assertEquals(3, r.rejected.size());
        assertTrue(r.rejected.get("i").contains("abc"));
        assertTrue(r.rejected.containsKey("o"));
        assertTrue(r.rejected.containsKey("s"));
        assertEquals(1, prefs.getInt("i", 0));
        assertEquals(7, prefs.getInt("j", 0));
        assertEquals(1, r.applied.size());
    }

    @Test
    public void profileIsCreatedWithTypedOptions() throws Exception {
        prefs.edit().putInt("seekbar_bitrate", 1).putString("list_x", "a").commit();
        TuningApplier.ApplyResult r = apply(
                "{\"profiles\":{\"Test\":{\"seekbar_bitrate\":\"20000\",\"list_x\":5,\"flag\":true,\"gone\":null}}}");
        assertTrue(r.ok);
        Map<String, Object> o = profile("Test").getOptions();
        assertTrue(o.get("seekbar_bitrate") instanceof Integer);
        assertEquals(20000, ((Number) o.get("seekbar_bitrate")).intValue());
        assertEquals("5", o.get("list_x"));
        assertEquals(Boolean.TRUE, o.get("flag"));
        assertFalse(o.containsKey("gone"));
        assertTrue(r.applied.contains("profile/Test/seekbar_bitrate"));

        apply("{\"profiles\":{\"Test\":{\"flag\":null}}}");
        assertFalse(profile("Test").getOptions().containsKey("flag"));
    }

    @Test
    public void activeProfileCanBeSetAndCleared() throws Exception {
        apply("{\"profiles\":{\"A\":{}},\"activeProfile\":\"A\"}");
        assertEquals("A", pm.getActive().getName());
        TuningApplier.ApplyResult bad = apply("{\"activeProfile\":\"nope\"}");
        assertTrue(bad.rejected.containsKey("activeProfile"));
        assertEquals("A", pm.getActive().getName());
        apply("{\"activeProfile\":\"\"}");
        assertNull(pm.getActive());
    }

    @Test
    public void backupIsWrittenOnceAndNotOverwritten() throws Exception {
        File backup = new File(ctx.getFilesDir(), TuningApplier.BACKUP_FILE);
        prefs.edit().putInt("i", 1).commit();
        apply("{\"rev\":\"x\"}");
        assertFalse(backup.exists());
        apply("{\"global\":{\"i\":2}}");
        assertTrue(backup.exists());
        String content = backupText();
        apply("{\"global\":{\"i\":3,\"extra\":\"more\"}}");
        assertEquals(content, backupText());
    }

    @Test
    public void restoreBringsBackOriginalValuesAndTypes() throws Exception {
        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("k", 5);
        UUID id = UUID.randomUUID();
        pm.add(new SettingsProfile(id, "Orig", 1, 2, opts));
        pm.setActive(id);
        prefs.edit().putInt("i", 1).putString("s", "x").putBoolean("b", true).putFloat("f", 1.5f)
                .putLong("l", 5000000000L).putStringSet("set", new HashSet<>(Arrays.asList("p", "q"))).commit();

        apply("{\"global\":{\"i\":9,\"s\":\"y\",\"b\":false,\"new\":1},"
                + "\"profiles\":{\"Orig\":{\"k\":null},\"Other\":{\"z\":1}},\"activeProfile\":\"Other\"}");
        assertEquals(9, prefs.getInt("i", 0));

        TuningApplier.ApplyResult r = apply("{\"restore\":true}");
        assertTrue(r.restoredBackup);
        assertEquals(1, prefs.getInt("i", 0));
        assertEquals("x", prefs.getString("s", null));
        assertTrue(prefs.getBoolean("b", false));
        assertEquals(1.5f, prefs.getFloat("f", 0), 0);
        assertEquals(5000000000L, prefs.getLong("l", 0));
        assertEquals(new HashSet<>(Arrays.asList("p", "q")), prefs.getStringSet("set", null));
        assertFalse(prefs.contains("new"));
        assertEquals(1, pm.getProfiles().size());
        assertEquals(id, pm.getActive().getUuid());
        assertEquals(5, ((Number) pm.getActive().getOptions().get("k")).intValue());
    }

    @Test
    public void snapshotHasTheExpectedKeys() throws Exception {
        prefs.edit().putInt("i", 1).putStringSet("set", new HashSet<>(Arrays.asList("p"))).commit();
        apply("{\"profiles\":{\"A\":{\"k\":1}},\"activeProfile\":\"A\"}");
        JSONObject s = TuningApplier.snapshotState(ctx, "rev1");
        for (String key : new String[]{"device", "appVersion", "lastAppliedRev", "global", "profiles",
                "activeProfile", "awayProfileId", "effectiveProfile"}) {
            assertTrue(key, s.has(key));
        }
        assertEquals("rev1", s.getString("lastAppliedRev"));
        assertEquals(1, s.getJSONObject("global").getInt("i"));
        assertEquals("p", s.getJSONObject("global").getJSONArray("set").getString(0));
        JSONObject p = s.getJSONArray("profiles").getJSONObject(0);
        assertEquals("A", p.getString("name"));
        assertTrue(p.getBoolean("active"));
        assertEquals(1, p.getJSONObject("options").getInt("k"));
        assertEquals("A", s.getString("activeProfile"));
        assertEquals("A", s.getString("effectiveProfile"));
    }

    @Test
    public void wrongTypeThatBreaksLoadingIsRolledBack() throws Exception {
        prefs.edit().putString("list_fps", "60").commit();
        // list_resolution is read with getString, so an int stored for it would crash every stream start
        TuningApplier.ApplyResult r = apply("{\"global\": {\"list_fps\": \"90\", \"list_resolution\": 1080}}");
        assertFalse(r.changed);
        assertTrue(r.error, r.error.startsWith("rolled back"));
        assertEquals("60", prefs.getString("list_fps", null));
        assertFalse(prefs.contains("list_resolution"));
    }
}
