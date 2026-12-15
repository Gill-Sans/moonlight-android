package com.limelight.tuning;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import androidx.preference.PreferenceManager;
import androidx.test.core.app.ApplicationProvider;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

@Config(sdk = {33}, shadows = {com.limelight.shadows.ShadowMoonBridge.class, com.limelight.shadows.ShadowGameManager.class})
@RunWith(RobolectricTestRunner.class)
public class RemoteTuningClientTest {
    private Context ctx;
    private ServerSocket server;
    private String baseUrl;
    private volatile String configJson = "{\"rev\":\"r1\",\"global\":{\"remote_test_key\":42}}";
    private final List<String> acks = new CopyOnWriteArrayList<>();
    private final List<String> states = new CopyOnWriteArrayList<>();
    private final List<String> stats = new CopyOnWriteArrayList<>();
    private final AtomicInteger applied = new AtomicInteger();
    private RemoteTuningClient client;

    @Before
    public void setUp() throws Exception {
        ctx = ApplicationProvider.getApplicationContext();
        PreferenceManager.getDefaultSharedPreferences(ctx).edit().clear().commit();
        ctx.getSharedPreferences("remote_tuning", Context.MODE_PRIVATE).edit().clear().commit();
        server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::serve);
        t.setDaemon(true);
        t.start();
        baseUrl = "http://127.0.0.1:" + server.getLocalPort() + "/tuning/";
    }

    @After
    public void tearDown() throws IOException {
        if (client != null) {
            client.stop();
        }
        server.close();
    }

    // Minimal HTTP/1.1 server (the JDK HttpServer is not visible to Android unit tests)
    private void serve() {
        while (!server.isClosed()) {
            try (Socket c = server.accept()) {
                handle(c);
            } catch (IOException e) {
                // closed or client gone
            }
        }
    }

    private void handle(Socket c) throws IOException {
        InputStream in = new BufferedInputStream(c.getInputStream());
        String requestLine = readLine(in);
        int length = 0;
        for (String h; !(h = readLine(in)).isEmpty(); ) {
            if (h.toLowerCase().startsWith("content-length:")) {
                length = Integer.parseInt(h.substring(15).trim());
            }
        }
        byte[] body = new byte[length];
        for (int off = 0; off < length; ) {
            int n = in.read(body, off, length - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        String path = requestLine.split(" ")[1];
        String text = new String(body, StandardCharsets.UTF_8);
        String reply = "";
        if (path.endsWith("/config")) {
            reply = configJson;
        } else if (path.endsWith("/ack")) {
            acks.add(text);
        } else if (path.endsWith("/state")) {
            states.add(text);
        } else if (path.endsWith("/stats")) {
            stats.add(text);
        }
        byte[] out = reply.getBytes(StandardCharsets.UTF_8);
        OutputStream os = c.getOutputStream();
        os.write(("HTTP/1.1 200 OK\r\nContent-Length: " + out.length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        os.write(out);
        os.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int ch; (ch = in.read()) >= 0 && ch != '\n'; ) {
            if (ch != '\r') {
                b.write(ch);
            }
        }
        return b.toString("UTF-8");
    }

    private RemoteTuningClient newClient() {
        return new RemoteTuningClient(ctx, baseUrl, rev -> applied.incrementAndGet(), () -> {
            try {
                return new JSONObject().put("rxFps", 60);
            } catch (Exception e) {
                return null;
            }
        }, 50, 50);
    }

    private void waitFor(BooleanSupplier cond) throws Exception {
        long end = System.currentTimeMillis() + 10000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > end) {
                throw new AssertionError("timed out");
            }
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
        }
    }

    // Lets several poll cycles pass while running main-thread posts
    private void settle() throws Exception {
        for (int i = 0; i < 30; i++) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
        }
    }

    @Test
    public void appliesOnceAcksPostsStateAndStats() throws Exception {
        client = newClient();
        client.start();
        client.start();
        waitFor(() -> applied.get() == 1 && !acks.isEmpty() && states.size() >= 2 && !stats.isEmpty());
        settle();

        assertEquals(1, applied.get());
        assertEquals(1, acks.size());
        JSONObject ack = new JSONObject(acks.get(0));
        assertEquals("r1", ack.getString("rev"));
        assertTrue(ack.getBoolean("ok"));
        assertEquals("remote_test_key", ack.getJSONArray("applied").getString(0));
        assertEquals(42, PreferenceManager.getDefaultSharedPreferences(ctx).getInt("remote_test_key", 0));
        assertEquals("r1", ctx.getSharedPreferences("remote_tuning", Context.MODE_PRIVATE)
                .getString("last_applied_rev", ""));

        assertEquals("r1", new JSONObject(states.get(states.size() - 1)).getString("lastAppliedRev"));
        JSONObject s = new JSONObject(stats.get(stats.size() - 1));
        assertEquals(60, s.getInt("rxFps"));
        assertTrue(s.has("rev"));
    }

    @Test
    public void doesNotReapplyTheSameRevAfterARestart() throws Exception {
        client = newClient();
        client.start();
        waitFor(() -> applied.get() == 1 && !acks.isEmpty());
        client.stop();

        client = newClient();
        client.start();
        int statsBefore = stats.size();
        waitFor(() -> stats.size() > statsBefore + 2);
        settle();
        assertEquals(1, applied.get());
        assertEquals(1, acks.size());

        configJson = "{\"rev\":\"r2\",\"global\":{\"remote_test_key\":43}}";
        waitFor(() -> applied.get() == 2);
        assertEquals(43, PreferenceManager.getDefaultSharedPreferences(ctx).getInt("remote_test_key", 0));
    }

    @Test
    public void noListenerCallsAfterStop() throws Exception {
        client = newClient();
        client.start();
        client.stop();
        int before = applied.get();
        settle();
        assertEquals(before, applied.get());
    }

    @Test
    public void rejectOnlyConfigIsAckedWithoutRestart() throws Exception {
        configJson = "{\"rev\":\"bad\",\"global\":{\"remote_test_key\":{\"a\":1}}}";
        client = newClient();
        client.start();
        waitFor(() -> !acks.isEmpty());
        settle();
        assertEquals(0, applied.get());
        JSONObject ack = new JSONObject(acks.get(0));
        assertFalse(ack.getBoolean("ok"));
        assertTrue(ack.getJSONObject("rejected").has("remote_test_key"));
    }

    @Test
    public void eventPostedJustBeforeStopStillArrives() throws Exception {
        client = newClient();
        client.postEvent("ignored before start", 1);
        client.start();
        client.postEvent("terminated", -100);
        client.stop();
        client.postEvent("ignored after stop", 2);
        waitFor(() -> stats.stream().anyMatch(s -> s.contains("\"event\"")));
        settle();
        long events = stats.stream().filter(s -> s.contains("\"event\"")).count();
        assertEquals(1, events);
        JSONObject e = new JSONObject(stats.stream().filter(s -> s.contains("\"event\"")).findFirst().get());
        assertEquals("terminated", e.getString("event"));
        assertEquals(-100, e.getInt("code"));
    }
}
