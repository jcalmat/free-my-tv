package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Philips Hue rooms in the bottom drawer: one tile per room, OK opens a menu (turn the room on or off, or one of its
 * scenes, as in the Hue app). The bridge's address comes with the build (config.properties: hue_bridge, optionally
 * hue_rooms); the bridge key never does, since any app on the TV can read an installed APK: `tools/hue_pair.py` makes
 * it (the person presses the bridge's button) and sends it over adb into the app's private files (Secrets). Talks
 * to the bridge's v1 API over plain HTTP on the local network only (build.sh's lan_server): the one host is the bridge.
 * Rooms and zones only: no single lights, no entertainment areas, and nothing that unlocks or opens anything.
 */
final class Hue {
    private Hue() {}

    /** At most this many tiles: the drawer's row stays readable next to the inputs and shortcuts. */
    static final int MAX = 8;
    /** Scenes in a room's menu (the panel has to fit the screen with the toggle and Cancel). */
    static final int MAX_SCENES = 8;
    /** While the drawer is open, the rooms are read again this often. */
    static final long REFRESH_MS = 30_000;
    private static final long SCENES_MS = 5 * 60_000;

    private static final String BRIDGE = trimSlash(Config.HUE_BRIDGE.trim());

    static final class Scene {
        final String id, name;

        Scene(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    /** One room (or zone) of the bridge. Its name, state and scenes change as the bridge answers. */
    static final class Room {
        final String id;
        volatile String name;
        volatile boolean anyOn, known;
        volatile List<Scene> scenes = Collections.emptyList();

        Room(String id, String name) {
            this.id = id;
            this.name = name;
        }

        /** Lit tile: at least one light of the room is on. */
        boolean on() {
            return known && anyOn;
        }
    }

    private static volatile List<Room> rooms = Collections.emptyList();
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hue");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean loaded, fetching;
    /** Whether the key file was there at the last look (hasKey, key()): what the UI thread goes by. */
    private static volatile boolean keyThere;
    private static volatile long scenesAt;

    /** Built with a bridge address (Config.HUE): only then does anything here run. */
    static boolean offered() {
        return Config.HUE && !BRIDGE.isEmpty();
    }

    /** A file read: not for the UI thread (onNow keeps what the last look saw). */
    static boolean hasKey(Context c) {
        return keyThere = !Secrets.get(c, Secrets.HUE_KEY).isEmpty();
    }

    private static boolean onNow() {
        return offered() && keyThere;
    }

    /** Built with a bridge and the key sent (as last seen): the drawer reads the rooms, even before there is a tile. */
    static boolean active() {
        return onNow();
    }

    /** The drawer's tiles, one per room, with the names last read from the bridge. Off the UI thread (it reads files). */
    static List<HomeApps.Item> items(Context c) {
        return offered() && hasKey(c) ? tiles(c) : new ArrayList<>();
    }

    /** items(), with the key as last seen: for the UI thread, once items() or a read has run. */
    static List<HomeApps.Item> itemsNow(Context c) {
        return onNow() ? tiles(c) : new ArrayList<>();
    }

    private static List<HomeApps.Item> tiles(Context c) {
        loadCached(c);
        List<HomeApps.Item> out = new ArrayList<>();
        for (Room r : rooms) out.add(HomeApps.hue(r));
        return out;
    }

    // MARK: - Reading the rooms

    /** Reads the rooms (and now and then their scenes), off the main thread; `done` runs on the main thread when they're in. */
    static void refresh(Context c, Runnable done) {
        if (!onNow() || fetching) return;
        fetching = true;
        final Context app = c.getApplicationContext();
        IO.execute(() -> {
            boolean changed;
            try {
                String key = key(app);
                changed = readRooms(key);
                if (System.currentTimeMillis() - scenesAt > SCENES_MS) {
                    readScenes(key);
                    scenesAt = System.currentTimeMillis();
                }
            } catch (IOException e) {
                AppLog.w("hue: " + e.getMessage());
                changed = false;
                for (Room r : rooms) {
                    changed |= r.known;
                    r.known = false;   // shown dimmed, as not read, until the bridge answers again
                }
            } finally {
                fetching = false;
            }
            if (changed) saveCached(app);
            if (done != null) MAIN.post(done);
        });
    }

    /** True if the rooms or a state changed. */
    private static boolean readRooms(String key) throws IOException {
        JSONObject groups;
        try {
            groups = new JSONObject(request(key, "GET", "/groups", null));
        } catch (JSONException e) {
            throw new IOException("unexpected answer for the rooms");
        }
        List<String> ids = new ArrayList<>();
        for (Iterator<String> it = groups.keys(); it.hasNext(); ) ids.add(it.next());
        Collections.sort(ids, NUMERIC);
        List<Room> before = rooms, found = new ArrayList<>();
        boolean changed = false;
        for (String id : ids) {
            JSONObject g = groups.optJSONObject(id);
            if (g == null) continue;
            String type = g.optString("type", "");
            if (!type.equals("Room") && !type.equals("Zone")) continue;
            String name = g.optString("name", "").trim();
            if (name.isEmpty()) name = "Hue " + id;
            JSONObject state = g.optJSONObject("state");
            boolean on = state != null && state.optBoolean("any_on", false);
            Room room = null;
            for (Room r : before) if (r.id.equals(id)) room = r;
            if (room == null) {
                room = new Room(id, name);
                changed = true;
            }
            changed |= !name.equals(room.name) || !room.known || room.anyOn != on;
            room.name = name;
            room.anyOn = on;
            room.known = true;
            found.add(room);
        }
        found = only(found);
        if (found.size() > MAX) {
            AppLog.w("hue: more than " + MAX + " rooms, " + (found.size() - MAX) + " left out");
            found = new ArrayList<>(found.subList(0, MAX));
        }
        changed |= found.size() != before.size();
        for (int i = 0; !changed && i < found.size(); i++) changed = found.get(i) != before.get(i);
        rooms = Collections.unmodifiableList(found);
        return changed;
    }

    /** hue_rooms (names, comma separated): only those, in that order; empty = every room, the bridge's order. */
    private static List<Room> only(List<Room> all) {
        String setting = Config.HUE_ROOMS.trim();
        if (setting.isEmpty()) return all;
        List<Room> out = new ArrayList<>();
        for (String raw : setting.split(",")) {
            String want = raw.trim().toLowerCase(Locale.ROOT);
            if (want.isEmpty()) continue;
            for (Room r : all) if (r.name.toLowerCase(Locale.ROOT).equals(want) && !out.contains(r)) out.add(r);
        }
        return out;
    }

    /** The scenes of each room: the bridge's group scenes, the ones the Hue app lists (not the temporary ones). */
    private static void readScenes(String key) throws IOException {
        JSONObject all;
        try {
            all = new JSONObject(request(key, "GET", "/scenes", null));
        } catch (JSONException e) {
            throw new IOException("unexpected answer for the scenes");
        }
        for (Room room : rooms) {
            List<Scene> list = new ArrayList<>();
            for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                String id = it.next();
                JSONObject s = all.optJSONObject(id);
                if (s == null || !"GroupScene".equals(s.optString("type")) || !room.id.equals(s.optString("group"))) continue;
                if (s.optBoolean("recycle", false)) continue;
                String name = s.optString("name", "").trim();
                if (!name.isEmpty()) list.add(new Scene(id, name));
            }
            Collections.sort(list, (a, b) -> a.name.compareToIgnoreCase(b.name));
            if (list.size() > MAX_SCENES) list = new ArrayList<>(list.subList(0, MAX_SCENES));
            room.scenes = Collections.unmodifiableList(list);
        }
    }

    private static final Comparator<String> NUMERIC = (a, b) -> {
        try {
            return Integer.compare(Integer.parseInt(a), Integer.parseInt(b));
        } catch (NumberFormatException e) {
            return a.compareTo(b);
        }
    };

    // MARK: - OK on a room

    interface Result {
        void done(boolean ok);
    }

    /** The room goes on or off. It shows its new state at once; read again a moment later, and put back if it failed. */
    static void toggle(Context c, Room room, Result result) {
        send(c, room, room.on() ? "{\"on\":false}" : "{\"on\":true}", !room.on(), result);
    }

    /** The room takes one of its scenes (and turns on, as the scene does). */
    static void recall(Context c, Room room, Scene scene, Result result) {
        send(c, room, "{\"scene\":" + JSONObject.quote(scene.id) + "}", true, result);
    }

    private static void send(Context c, Room room, String body, boolean willBeOn, Result result) {
        if (!onNow()) {
            if (result != null) result.done(false);
            return;
        }
        final Context app = c.getApplicationContext();
        final boolean before = room.anyOn;
        room.anyOn = willBeOn;
        room.known = true;
        IO.execute(() -> {
            boolean ok;
            String key = "";
            try {
                key = key(app);
                request(key, "PUT", "/groups/" + room.id + "/action", body);
                ok = true;
            } catch (IOException e) {
                AppLog.w("hue: " + room.name + ": " + e.getMessage());
                room.anyOn = before;
                ok = false;
            }
            final boolean worked = ok;
            MAIN.post(() -> {
                if (result != null) result.done(worked);
            });
            if (ok) {
                // The bridge answers before the lights have changed: read it once they have.
                try {
                    Thread.sleep(1200);
                    readRooms(key);
                } catch (InterruptedException | IOException ignored) {
                }
                if (result != null) MAIN.post(() -> result.done(true));
            }
        });
    }

    // MARK: - Turning it off

    /** Names kept so the tiles are there before the bridge answers. */
    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences("hue", Context.MODE_PRIVATE);
    }

    private static void loadCached(Context c) {
        if (loaded) return;
        loaded = true;
        if (!rooms.isEmpty()) return;
        try {
            JSONArray a = new JSONArray(prefs(c).getString("rooms", "[]"));
            List<Room> list = new ArrayList<>();
            for (int i = 0; i < a.length() && list.size() < MAX; i++) {
                JSONObject o = a.getJSONObject(i);
                list.add(new Room(o.getString("id"), o.getString("name")));
            }
            rooms = Collections.unmodifiableList(list);
        } catch (JSONException ignored) {
        }
    }

    private static void saveCached(Context c) {
        JSONArray a = new JSONArray();
        try {
            for (Room r : rooms) a.put(new JSONObject().put("id", r.id).put("name", r.name));
        } catch (JSONException ignored) {
        }
        prefs(c).edit().putString("rooms", a.toString()).apply();
    }

    // MARK: - The bridge key, made by tools/hue_pair.py (Secrets)

    /** Read at each round, so a key sent (or taken away) while the home screen runs counts at once. Never logged. */
    private static String key(Context c) throws IOException {
        String k = Secrets.get(c, Secrets.HUE_KEY);
        keyThere = !k.isEmpty();
        if (k.isEmpty()) throw new IOException("no key: run tools/hue_pair.py");
        return k;
    }

    private static String trimSlash(String url) {
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    /** The bridge answers 200 even to a refused call, with a list holding an "error": that is a failure too. */
    private static String request(String key, String method, String path, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(BRIDGE + "/api/" + key + path).openConnection();
        // A redirect would carry the key to wherever it points, and past lan_server's check: none is followed.
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        c.setRequestMethod(method);
        c.setRequestProperty("User-Agent", "FreeMyTV");
        try {
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) throw new IOException("HTTP " + code + ": redirects aren't followed");
            if (code != 200) throw new IOException("HTTP " + code);
            String text;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                text = out.toString(StandardCharsets.UTF_8.name());
            }
            if (text.trim().startsWith("[")) {
                try {
                    JSONArray a = new JSONArray(text);
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject e = a.optJSONObject(i) == null ? null : a.optJSONObject(i).optJSONObject("error");
                        if (e == null) continue;
                        int type = e.optInt("type");
                        throw new IOException(type == 1 ? "the key was refused (unauthorized user)" : "bridge error " + type);
                    }
                } catch (JSONException ignored) {
                }
            }
            return text;
        } finally {
            c.disconnect();
        }
    }
}
