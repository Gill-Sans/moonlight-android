package com.limelight.tuning;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.preference.PreferenceManager;

import com.limelight.BuildConfig;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.profiles.ProfilesManager;
import com.limelight.profiles.SettingsProfile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Applies a remote tuning config (see the design spec) to the global prefs and the profiles. */
public class TuningApplier {
    static final String BACKUP_FILE = "remote_tuning_backup.json";

    public static class ApplyResult {
        public boolean ok;
        public boolean changed;
        public boolean restoredBackup;
        public String error;
        public final List<String> applied = new ArrayList<>();
        public final Map<String, String> rejected = new LinkedHashMap<>();

        public JSONObject toAckJson(String rev) {
            JSONObject o = new JSONObject();
            try {
                o.put("rev", rev);
                o.put("ok", ok);
                o.put("applied", new JSONArray(applied));
                o.put("rejected", new JSONObject(rejected));
                o.put("restoredBackup", restoredBackup);
                if (error != null) {
                    o.put("error", error);
                }
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            return o;
        }
    }

    /** Main thread only. Never throws: failures end up in the result. */
    public static ApplyResult apply(Context ctx, JSONObject config) {
        ApplyResult r = new ApplyResult();
        ProfilesManager pm = ProfilesManager.getInstance();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(ctx);
        JSONObject before = null;
        try {
            File backup = new File(ctx.getFilesDir(), BACKUP_FILE);
            boolean restore = config.optBoolean("restore", false);
            before = backupJson(prefs, pm);

            if (!backup.exists() && (restore || config.has("global") || config.has("profiles")
                    || config.has("activeProfile"))) {
                writeFile(backup, before);
            }
            if (restore) {
                restoreFrom(new JSONObject(readFile(backup)), prefs, pm);
                r.restoredBackup = true;
                r.applied.add("restore");
            }

            JSONObject global = config.optJSONObject("global");
            if (global != null) {
                applyGlobal(prefs, global, r);
            }
            JSONObject profiles = config.optJSONObject("profiles");
            if (profiles != null) {
                applyProfiles(prefs, pm, profiles, r);
            }
            if (config.has("activeProfile")) {
                applyActive(pm, config.optString("activeProfile", ""), r);
            }
            pm.save(ctx);
            // A value of the wrong type would crash every stream start, so check the settings still load
            PreferenceConfiguration.readPreferences(ctx);
        } catch (Throwable t) {
            r.error = String.valueOf(t);
            if (before != null) {
                try {
                    restoreFrom(before, prefs, pm);
                    pm.save(ctx);
                    r.applied.clear();
                    r.restoredBackup = false;
                    r.error = "rolled back: " + t;
                } catch (Throwable t2) {
                    r.error += "; rollback failed: " + t2;
                }
            }
        }
        r.changed = !r.applied.isEmpty();
        r.ok = r.error == null && r.rejected.isEmpty();
        return r;
    }

    public static JSONObject snapshotState(Context ctx, String lastAppliedRev) {
        JSONObject o = new JSONObject();
        try {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(ctx);
            ProfilesManager pm = ProfilesManager.getInstance();
            SettingsProfile active = pm.getActive();
            JSONObject global = new JSONObject();
            for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                global.put(e.getKey(), toJson(e.getValue()));
            }
            o.put("device", Build.MODEL);
            o.put("appVersion", BuildConfig.VERSION_NAME);
            o.put("lastAppliedRev", lastAppliedRev);
            o.put("global", global);
            o.put("profiles", profilesJson(pm));
            o.put("activeProfile", active == null ? JSONObject.NULL : active.getName());
            o.put("awayProfileId", prefs.getString(ProfilesManager.AWAY_PROFILE_PREF_STRING, ""));
            SettingsProfile effective = pm.getEffective();
            o.put("effectiveProfile", effective == null ? JSONObject.NULL : effective.getName());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    private static void applyGlobal(SharedPreferences prefs, JSONObject global, ApplyResult r) {
        Map<String, ?> all = prefs.getAll();
        SharedPreferences.Editor ed = prefs.edit();
        for (Iterator<String> it = global.keys(); it.hasNext(); ) {
            String key = it.next();
            Object v = global.opt(key);
            try {
                if (v == null || v == JSONObject.NULL) {
                    ed.remove(key);
                } else {
                    put(ed, key, coerce(all.get(key), v));
                }
                r.applied.add(key);
            } catch (IllegalArgumentException e) {
                r.rejected.put(key, e.getMessage());
            }
        }
        ed.commit();
    }

    private static void applyProfiles(SharedPreferences prefs, ProfilesManager pm, JSONObject profiles,
                                      ApplyResult r) {
        Map<String, ?> all = prefs.getAll();
        for (Iterator<String> it = profiles.keys(); it.hasNext(); ) {
            String name = it.next();
            JSONObject opts = profiles.optJSONObject(name);
            if (opts == null) {
                r.rejected.put("profile/" + name, "expected an object");
                continue;
            }
            SettingsProfile p = findProfile(pm, name);
            boolean isNew = p == null;
            if (isNew) {
                long now = System.currentTimeMillis();
                p = new SettingsProfile(UUID.randomUUID(), name, now, now, new LinkedHashMap<String, Object>());
            }
            Map<String, Object> options = new LinkedHashMap<>(p.getOptions() == null
                    ? new LinkedHashMap<String, Object>() : p.getOptions());
            for (Iterator<String> kt = opts.keys(); kt.hasNext(); ) {
                String key = kt.next();
                Object v = opts.opt(key);
                try {
                    if (v == null || v == JSONObject.NULL) {
                        options.remove(key);
                    } else {
                        options.put(key, coerce(all.get(key), v));
                    }
                    r.applied.add("profile/" + name + "/" + key);
                } catch (IllegalArgumentException e) {
                    r.rejected.put("profile/" + name + "/" + key, e.getMessage());
                }
            }
            p.setOptions(options);
            p.setModifiedUtc(System.currentTimeMillis());
            if (isNew) {
                pm.add(p);
                r.applied.add("profile/" + name);
            } else {
                pm.update(p);
            }
        }
    }

    private static void applyActive(ProfilesManager pm, String name, ApplyResult r) {
        if (name.isEmpty()) {
            pm.setActive(null);
        } else {
            SettingsProfile p = findProfile(pm, name);
            if (p == null) {
                r.rejected.put("activeProfile", "no profile named " + name);
                return;
            }
            pm.setActive(p.getUuid());
        }
        r.applied.add("activeProfile");
    }

    private static SettingsProfile findProfile(ProfilesManager pm, String name) {
        for (SettingsProfile p : pm.getProfiles()) {
            if (name.equals(p.getName())) {
                return p;
            }
        }
        return null;
    }

    /** Converts a JSON value to the pref type of the stored value (null when unknown). */
    static Object coerce(Object stored, Object v) {
        if (v instanceof JSONObject) {
            throw new IllegalArgumentException("nested objects are not supported");
        }
        if (v instanceof JSONArray) {
            if (stored != null && !(stored instanceof Set)) {
                throw new IllegalArgumentException("expected " + stored.getClass().getSimpleName() + ", got an array");
            }
            JSONArray a = (JSONArray) v;
            Set<String> set = new LinkedHashSet<>();
            for (int i = 0; i < a.length(); i++) {
                Object o = a.opt(i);
                if (!(o instanceof String)) {
                    throw new IllegalArgumentException("array must contain only strings");
                }
                set.add((String) o);
            }
            return set;
        }
        if (stored instanceof Set) {
            throw new IllegalArgumentException("expected an array of strings");
        }
        if (stored instanceof String) {
            if (v instanceof Number) {
                double d = ((Number) v).doubleValue();
                return d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf((long) d) : v.toString();
            }
            return v.toString();
        }
        if (stored instanceof Boolean) {
            if (v instanceof Boolean) {
                return v;
            }
            if (v instanceof String && (v.equals("true") || v.equals("false"))) {
                return Boolean.valueOf((String) v);
            }
            throw new IllegalArgumentException("expected true or false, got " + v);
        }
        if (stored instanceof Number) {
            double d = toDouble(v);
            if (stored instanceof Float) {
                return (float) d;
            }
            if (d != Math.rint(d)) {
                throw new IllegalArgumentException("expected a whole number, got " + v);
            }
            if (stored instanceof Long) {
                return (long) d;
            }
            if (d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("out of range for an int: " + v);
            }
            return (int) d;
        }
        // No stored value: the JSON type decides
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d != Math.rint(d)) {
                return (float) d;
            }
            return d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE ? (Object) (int) d : (Object) (long) d;
        }
        return v;
    }

    private static double toDouble(Object v) {
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("not a number: " + v);
            }
        }
        throw new IllegalArgumentException("expected a number, got " + v);
    }

    private static void put(SharedPreferences.Editor ed, String key, Object v) {
        if (v instanceof Boolean) {
            ed.putBoolean(key, (Boolean) v);
        } else if (v instanceof Integer) {
            ed.putInt(key, (Integer) v);
        } else if (v instanceof Long) {
            ed.putLong(key, (Long) v);
        } else if (v instanceof Float) {
            ed.putFloat(key, (Float) v);
        } else if (v instanceof String) {
            ed.putString(key, (String) v);
        } else {
            @SuppressWarnings("unchecked")
            Set<String> set = (Set<String>) v;
            ed.putStringSet(key, set);
        }
    }

    // ---- backup / restore ----

    private static JSONObject backupJson(SharedPreferences prefs, ProfilesManager pm) throws JSONException {
        JSONObject p = new JSONObject();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            Object v = e.getValue();
            String t = v instanceof Boolean ? "boolean" : v instanceof Integer ? "int" : v instanceof Long ? "long"
                    : v instanceof Float ? "float" : v instanceof Set ? "set" : "string";
            p.put(e.getKey(), new JSONObject().put("t", t).put("v", toJson(v)));
        }
        return new JSONObject().put("prefs", p).put("profiles", profilesJson(pm));
    }

    private static void writeFile(File file, JSONObject b) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void restoreFrom(JSONObject b, SharedPreferences prefs, ProfilesManager pm) throws Exception {
        JSONObject p = b.getJSONObject("prefs");
        SharedPreferences.Editor ed = prefs.edit().clear();
        for (Iterator<String> it = p.keys(); it.hasNext(); ) {
            String key = it.next();
            JSONObject e = p.getJSONObject(key);
            Object v = e.get("v");
            switch (e.getString("t")) {
                case "boolean": ed.putBoolean(key, (Boolean) v); break;
                case "int": ed.putInt(key, ((Number) v).intValue()); break;
                case "long": ed.putLong(key, ((Number) v).longValue()); break;
                case "float": ed.putFloat(key, ((Number) v).floatValue()); break;
                case "set": ed.putStringSet(key, (Set<String>) fromJson(v)); break;
                default: ed.putString(key, (String) v);
            }
        }
        ed.commit();

        for (SettingsProfile sp : pm.getProfiles()) {
            pm.delete(sp.getUuid());
        }
        UUID active = null;
        JSONArray arr = b.getJSONArray("profiles");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            JSONObject opts = o.getJSONObject("options");
            Map<String, Object> options = new LinkedHashMap<>();
            for (Iterator<String> it = opts.keys(); it.hasNext(); ) {
                String key = it.next();
                options.put(key, fromJson(opts.get(key)));
            }
            UUID id = UUID.fromString(o.getString("uuid"));
            pm.add(new SettingsProfile(id, o.getString("name"), o.getLong("createdUtc"),
                    o.getLong("modifiedUtc"), options));
            if (o.getBoolean("active")) {
                active = id;
            }
        }
        pm.setActive(active);
    }

    private static String readFile(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        }
    }

    // ---- JSON helpers ----

    private static JSONArray profilesJson(ProfilesManager pm) throws JSONException {
        SettingsProfile active = pm.getActive();
        JSONArray arr = new JSONArray();
        for (SettingsProfile p : pm.getProfiles()) {
            JSONObject options = new JSONObject();
            if (p.getOptions() != null) {
                for (Map.Entry<String, Object> e : p.getOptions().entrySet()) {
                    options.put(e.getKey(), toJson(e.getValue()));
                }
            }
            arr.put(new JSONObject()
                    .put("name", p.getName())
                    .put("uuid", p.getUuid().toString())
                    .put("active", active != null && active.getUuid().equals(p.getUuid()))
                    .put("options", options)
                    .put("createdUtc", p.getCreatedUtc())
                    .put("modifiedUtc", p.getModifiedUtc()));
        }
        return arr;
    }

    private static Object toJson(Object v) {
        return v instanceof Collection ? new JSONArray((Collection<?>) v) : v;
    }

    private static Object fromJson(Object v) throws JSONException {
        if (v instanceof JSONArray) {
            Set<String> set = new LinkedHashSet<>();
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) {
                set.add(a.getString(i));
            }
            return set;
        }
        return v;
    }
}
