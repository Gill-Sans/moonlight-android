package com.limelight.tuning;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.limelight.LimeLog;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Polls the host PC for setting changes and reports state and stream stats. See the design spec. */
public class RemoteTuningClient {
    public static final int PORT = 47900;
    private static final String PREFS = "remote_tuning";
    private static final String KEY_REV = "last_applied_rev";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    public interface Listener { void onTuningApplied(String rev); }    // main thread
    public interface StatsSource { JSONObject getStats(); }            // may return null; any thread

    private final Context context;
    private final String baseUrl;
    private final Listener listener;
    private final StatsSource stats;
    private final long pollMs;
    private final long statsMs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build();
    private final SharedPreferences revPrefs;
    private volatile ScheduledExecutorService executor;
    private volatile boolean stopped;

    public RemoteTuningClient(Context context, String host, Listener listener, StatsSource stats) {
        this(context, "http://" + bracket(host) + ":" + PORT + "/tuning/", listener, stats, 3000, 2000);
    }

    // Tests pass a local base URL (ending in a slash) and short intervals
    RemoteTuningClient(Context context, String baseUrl, Listener listener, StatsSource stats,
                       long pollMs, long statsMs) {
        this.context = context.getApplicationContext();
        this.baseUrl = baseUrl;
        this.listener = listener;
        this.stats = stats;
        this.pollMs = pollMs;
        this.statsMs = statsMs;
        this.revPrefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String bracket(String host) {
        return host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
    }

    public synchronized void start() {
        if (executor != null || stopped) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "RemoteTuning");
            t.setDaemon(true);
            return t;
        });
        executor.execute(guarded(this::postState));
        executor.scheduleWithFixedDelay(guarded(this::poll), 0, pollMs, TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(guarded(this::postStats), statsMs, statsMs, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        stopped = true;
        if (executor != null) {
            // Queued one-shot posts (ack, state) still run; the periodic tasks are cancelled
            executor.shutdown();
        }
    }

    /** Sends an event (a failed start, a dropped stream) to the host's stats log. Any thread. */
    public synchronized void postEvent(String event, int code) {
        if (executor == null || executor.isShutdown()) {
            return;
        }
        long t = System.currentTimeMillis();
        executor.execute(guarded(() -> post("stats", new JSONObject()
                .put("t", t).put("event", event).put("code", code).put("rev", lastRev()))));
    }

    private interface Task { void run() throws Exception; }

    private Runnable guarded(Task r) {
        return () -> {
            try {
                r.run();
            } catch (Throwable t) {
                LimeLog.warning("RemoteTuning: " + t);
            }
        };
    }

    private String lastRev() {
        return revPrefs.getString(KEY_REV, "");
    }

    private void poll() throws Exception {
        String body = get("config");
        JSONObject config = new JSONObject(body);
        final String rev = config.optString("rev", "");
        if (rev.isEmpty() || rev.equals(lastRev())) {
            return;
        }
        main.post(guarded(() -> applyOnMain(rev, config)));
    }

    private void applyOnMain(String rev, JSONObject config) {
        // The check-and-set of the rev happens here so two racing fetches apply once
        if (stopped || rev.equals(lastRev())) {
            return;
        }
        TuningApplier.ApplyResult result = TuningApplier.apply(context, config);
        revPrefs.edit().putString(KEY_REV, rev).commit();
        try {
            executor.execute(guarded(() -> {
                post("ack", result.toAckJson(rev));
                postState();
            }));
        } catch (RuntimeException e) {
            LimeLog.warning("RemoteTuning: ack not sent: " + e);
        }
        if (result.changed && !stopped) {
            listener.onTuningApplied(rev);
        }
    }

    private void postState() {
        post("state", TuningApplier.snapshotState(context, lastRev()));
    }

    private void postStats() throws Exception {
        JSONObject s = stats.getStats();
        if (s != null) {
            s.put("rev", lastRev());
            post("stats", s);
        }
    }

    private String get(String path) throws Exception {
        try (Response r = http.newCall(new Request.Builder().url(baseUrl + path).build()).execute()) {
            if (!r.isSuccessful() || r.body() == null) {
                throw new java.io.IOException("GET " + path + " -> " + r.code());
            }
            return r.body().string();
        }
    }

    private void post(String path, JSONObject json) {
        try (Response r = http.newCall(new Request.Builder().url(baseUrl + path)
                .post(RequestBody.create(json.toString(), JSON)).build()).execute()) {
            if (!r.isSuccessful()) {
                LimeLog.warning("RemoteTuning: POST " + path + " -> " + r.code());
            }
        } catch (Exception e) {
            LimeLog.warning("RemoteTuning: POST " + path + " failed: " + e);
        }
    }
}
