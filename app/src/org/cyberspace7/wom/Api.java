package org.cyberspace7.wom;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * upstream/server/api.php, ported to run in-process. Same routes, same validation, same JSON,
 * same on-disk layout (<files>/wom/wheels/<id>.json, media/<hex>.webp|mp3), so wheels can be
 * copied between a server's $WOM_DATA and the phone.
 *
 * Dropped, because only the app's own page can call it: the X-WoM/Origin checks and the per-IP
 * rate limits. Changed, because the phone has no ffmpeg or Piper: uploaded sounds are kept as
 * uploaded (the game still cuts them at 10 s), and voice lines are rendered on a computer instead
 * (tools/voices.py; labels still needing one are listed in voice-queue.txt, see Files).
 *
 * Calls arrive one at a time (Bridge's single worker thread), so there is no locking.
 */
final class Api {
    static final String VOICE = "en_GB-cori-high";
    static final int MAX_ITEMS = 48;
    static final int MAX_IMAGE = 12 * 1024 * 1024;
    static final int MAX_SOUND = 15 * 1024 * 1024;
    static final int IMAGE_EDGE = 1024;
    static final Set<String> SYNTHS = new HashSet<>(Arrays.asList("gong", "thunder", "bell"));
    static final int MAX_WHEELS = 200;
    static final long MAX_MEDIA_BYTES = 1024L * 1024 * 1024;

    private static final Pattern WS = Pattern.compile("\\s+"); // ICU's \s is Unicode-aware already
    private static final Pattern CTRL = Pattern.compile("[\\x00-\\x1F\\x7F]");
    private static final Pattern CTRL_ML = Pattern.compile("[\\x00-\\x09\\x0B-\\x1F\\x7F]");
    private static final Pattern WHEEL_ID = Pattern.compile("^[0-9a-f]{12}$");
    private static final Pattern ITEM_ID = Pattern.compile("^[0-9a-f]{8}$");
    private static final Pattern SYNTH = Pattern.compile("^synth:(\\w+)$");
    private static final Pattern STATUS_REF = Pattern.compile("^media/([0-9a-f]{16})\\.mp3$");

    static final class Reply {
        final int status;
        final String body;
        Reply(int status, String body) { this.status = status; this.body = body; }
    }

    /** Thrown anywhere to answer with an error, like api.php's fail(). */
    private static final class Fail extends RuntimeException {
        final int code;
        Fail(int code, String msg) { super(msg); this.code = code; }
    }

    private final org.cyberspace7.wom.Files files;
    private final File wheels, media;
    private final SecureRandom rng = new SecureRandom();

    Api(org.cyberspace7.wom.Files files) {
        this.files = files;
        wheels = new File(files.data, "wheels");
        media = new File(files.data, "media");
    }

    Reply handle(String method, String path, String body) {
        try {
            for (File d : new File[]{wheels, media}) {
                if (!d.isDirectory() && !d.mkdirs()) throw new Fail(500, "storage unavailable");
            }
            return route(method == null ? "GET" : method, path == null ? "" : path, body == null ? "" : body);
        } catch (Fail f) {
            return error(f.code, f.getMessage());
        } catch (JSONException | IOException | RuntimeException e) {
            return error(500, "the Wheel jammed: " + e.getClass().getSimpleName());
        }
    }

    private Reply route(String method, String path, String body) throws JSONException, IOException {
        if (!method.equals("GET") && !method.equals("POST") && !method.equals("HEAD")) throw new Fail(405, "method not allowed");
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }
        path = path.replaceAll("^/+|/+$", "");
        String[] seg = path.isEmpty() ? new String[0] : path.split("/");
        int n = seg.length;
        String top = n > 0 ? seg[0] : "";
        boolean post = method.equals("POST");

        if (top.equals("wheels") && !post && n == 1) {
            JSONArray list = new JSONArray();
            for (JSONObject w : allWheels()) {
                list.put(new JSONObject()
                        .put("id", w.getString("id"))
                        .put("name", w.optString("name"))
                        .put("description", w.optString("description"))
                        .put("count", w.getJSONArray("items").length())
                        .put("updated", w.optLong("updated", 0)));
            }
            return ok(new JSONObject().put("wheels", list));
        }
        if (top.equals("wheels") && !post && n == 2) {
            return ok(new JSONObject().put("wheel", withVoices(loadWheel(seg[1]))));
        }
        if (top.equals("wheels") && post && n <= 2) {
            JSONObject w = normalize(bodyJson(body));
            long now = now();
            if (n == 2) {
                JSONObject old = loadWheel(seg[1]);
                w.put("id", old.getString("id"));
                w.put("created", old.optLong("created", now));
            } else {
                if (wheelCount() >= MAX_WHEELS) throw new Fail(409, "The archive is full (" + MAX_WHEELS + " wheels). Delete one first.");
                w.put("id", hex(6));
                w.put("created", now);
            }
            w.put("updated", now);
            saveWheel(w);
            return ok(new JSONObject().put("wheel", withVoices(w)));
        }
        if (top.equals("wheels") && post && n == 3 && seg[2].equals("copy")) {
            JSONObject w = loadWheel(seg[1]);
            if (wheelCount() >= MAX_WHEELS) throw new Fail(409, "The archive is full (" + MAX_WHEELS + " wheels). Delete one first.");
            w.put("id", hex(6));
            w.put("name", substr("Copy of " + w.optString("name"), 60));
            long now = now();
            w.put("created", now).put("updated", now);
            saveWheel(w);
            return ok(new JSONObject().put("wheel", withVoices(w)));
        }
        if (top.equals("wheels") && post && n == 3 && seg[2].equals("delete")) {
            File f = wheelFile(seg[1]);
            if (!f.isFile()) throw new Fail(404, "no such wheel");
            if (!f.delete()) throw new Fail(500, "write failed");
            gcMedia();
            writeVoiceQueue();
            return ok(new JSONObject().put("ok", true));
        }
        if (top.equals("upload") && post && n == 1) {
            if (mediaBytes() >= MAX_MEDIA_BYTES) throw new Fail(507, "No room for more pictures or sounds right now.");
            JSONObject up = bodyJson(body);
            String kind = up.optString("kind");
            String data = up.optString("data", null);
            if (data == null) throw new Fail(400, "no file");
            byte[] bytes;
            try {
                bytes = Base64.decode(data, Base64.DEFAULT);
            } catch (IllegalArgumentException e) {
                throw new Fail(400, "upload failed");
            }
            if (kind.equals("image")) return ok(new JSONObject().put("url", storeImage(bytes)));
            if (kind.equals("sound")) return ok(new JSONObject().put("url", storeSound(bytes)).put("pending", true));
            throw new Fail(400, "unknown kind");
        }
        if (top.equals("status") && n == 1) {
            String u = "";
            for (String kv : query.split("&")) {
                if (kv.startsWith("u=")) u = URLDecoder.decode(kv.substring(2), "UTF-8");
            }
            Matcher m = STATUS_REF.matcher(u);
            if (!m.matches()) throw new Fail(400, "bad reference");
            return ok(new JSONObject().put("ready", files.exists(u)).put("failed", false));
        }
        throw new Fail(404, "not found");
    }

    // ---- storage ----

    private File wheelFile(String id) {
        if (!WHEEL_ID.matcher(id).matches()) throw new Fail(404, "no such wheel");
        return new File(wheels, id + ".json");
    }

    private JSONObject loadWheel(String id) {
        File f = wheelFile(id);
        JSONObject w = f.isFile() ? readJson(f) : null;
        if (w == null) throw new Fail(404, "no such wheel");
        return w;
    }

    private static JSONObject readJson(File f) {
        try {
            Object v = new JSONTokener(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)).nextValue();
            return v instanceof JSONObject ? (JSONObject) v : null;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private static void writeAtomic(File file, byte[] data) {
        File tmp = new File(file.getParentFile(), file.getName() + "." + Long.toHexString(System.nanoTime()) + ".tmp");
        try (OutputStream o = new FileOutputStream(tmp)) {
            o.write(data);
            o.flush();
            ((FileOutputStream) o).getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            throw new Fail(500, "write failed");
        }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            tmp.delete();
            throw new Fail(500, "write failed");
        }
    }

    private void saveWheel(JSONObject w) throws JSONException {
        writeAtomic(wheelFile(w.getString("id")), w.toString(2).getBytes(StandardCharsets.UTF_8));
        writeVoiceQueue();
    }

    private int wheelCount() {
        File[] l = wheels.listFiles((d, name) -> name.endsWith(".json"));
        return l == null ? 0 : l.length;
    }

    private List<JSONObject> allWheels() throws JSONException, IOException {
        seed();
        List<JSONObject> list = new ArrayList<>();
        File[] fs = wheels.listFiles((d, name) -> name.endsWith(".json"));
        if (fs != null) {
            for (File f : fs) {
                JSONObject w = readJson(f);
                if (w != null && w.has("id") && w.optJSONArray("items") != null) list.add(w);
            }
        }
        list.sort((a, b) -> Long.compare(a.optLong("created", 0), b.optLong("created", 0)));
        return list;
    }

    // First run: install the starter wheels once. Deleting them later is final.
    private void seed() throws JSONException, IOException {
        File mark = new File(wheels, ".seeded");
        if (mark.isFile()) return;
        Object v;
        try {
            v = new JSONTokener(new String(org.cyberspace7.wom.Files.readAll(files.starters()), StandardCharsets.UTF_8)).nextValue();
        } catch (IOException | JSONException e) {
            v = null;
        }
        long t = now();
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) {
                JSONObject w = normalize(a.opt(i));
                w.put("id", hex(6));
                w.put("created", t + i);
                w.put("updated", t);
                writeAtomic(wheelFile(w.getString("id")), w.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        }
        if (!mark.createNewFile() && !mark.isFile()) throw new Fail(500, "storage unavailable");
        writeVoiceQueue();
    }

    // ---- validation: everything that reaches disk goes through here ----

    static String text(Object o, int max, boolean multiline) {
        if (!(o instanceof String)) return "";
        String s = (String) o;
        s = multiline ? s.replace("\r\n", "\n") : WS.matcher(s).replaceAll(" ");
        s = (multiline ? CTRL_ML : CTRL).matcher(s).replaceAll("");
        return substr(s.trim(), max);
    }

    /** mb_substr($s, 0, $max): code points, not UTF-16 units. */
    static String substr(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    static String mediaRef(Object o, String kind) {
        if (!(o instanceof String) || ((String) o).isEmpty()) return "";
        String s = (String) o;
        if (kind.equals("sound")) {
            Matcher m = SYNTH.matcher(s);
            if (m.matches() && SYNTHS.contains(m.group(1))) return s;
        }
        String ext = kind.equals("image") ? "webp" : "mp3";
        return s.matches("^media/[0-9a-f]{16}\\." + ext + "$") ? s : "";
    }

    private JSONObject normalize(Object in) throws JSONException {
        if (!(in instanceof JSONObject)) throw new Fail(400, "expected a wheel");
        JSONObject w = (JSONObject) in;
        JSONArray items = new JSONArray();
        JSONArray src = w.optJSONArray("items");
        for (int i = 0; src != null && i < src.length() && i < MAX_ITEMS; i++) {
            Object o = src.opt(i);
            if (!(o instanceof JSONObject)) continue;
            JSONObject it = (JSONObject) o;
            String label = text(it.opt("label"), 48, false);
            if (label.isEmpty()) continue;
            Object id = it.opt("id");
            items.put(new JSONObject()
                    .put("id", id instanceof String && ITEM_ID.matcher((String) id).matches() ? id : hex(4))
                    .put("label", label)
                    .put("description", text(it.opt("description"), 2000, true))
                    .put("image", mediaRef(it.opt("image"), "image"))
                    .put("sound", mediaRef(it.opt("sound"), "sound"))
                    .put("weight", weight(it.opt("weight"))));
        }
        String name = text(w.opt("name"), 60, false);
        return new JSONObject()
                .put("name", name.isEmpty() ? "Untitled Wheel" : name)
                .put("description", text(w.opt("description"), 600, true))
                .put("items", items);
    }

    // max(1, min(10, (int)round((float)($it['weight'] ?? 5))))
    static int weight(Object o) {
        double d;
        if (o == null || o == JSONObject.NULL) d = 5;
        else if (o instanceof Number) d = ((Number) o).doubleValue();
        else if (o instanceof Boolean) d = (Boolean) o ? 1 : 0;
        else {
            Matcher m = Pattern.compile("^\\s*([+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?)").matcher(o.toString());
            d = m.find() ? Double.parseDouble(m.group(1)) : 0;
        }
        if (Double.isNaN(d)) d = 0;
        return (int) Math.max(1, Math.min(10, Math.round(d)));
    }

    private static JSONObject bodyJson(String raw) {
        try {
            Object v = new JSONTokener(raw).nextValue();
            if (v instanceof JSONObject) return (JSONObject) v;
        } catch (JSONException ignored) {
        }
        throw new Fail(400, "bad JSON");
    }

    // ---- voice lines ----

    static String voicePath(String label) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest((VOICE + "\n" + label).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("media/tts/");
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.append(".mp3").toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private JSONObject withVoices(JSONObject w) throws JSONException {
        JSONArray items = w.getJSONArray("items");
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            String v = voicePath(it.optString("label"));
            if (files.exists(v)) it.put("voice", v);
        }
        return w;
    }

    // Labels with no Piper line anywhere, one per line, for tools/voices.py to render. Lives
    // beside the override folder so plain adb can pull it.
    private void writeVoiceQueue() {
        if (files.override == null) return;
        Set<String> need = new LinkedHashSet<>();
        File[] fs = wheels.listFiles((d, name) -> name.endsWith(".json"));
        if (fs != null) {
            for (File f : fs) {
                JSONObject w = readJson(f);
                JSONArray items = w == null ? null : w.optJSONArray("items");
                for (int i = 0; items != null && i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    String label = it == null ? "" : it.optString("label");
                    if (!label.isEmpty() && !files.exists(voicePath(label))) need.add(label);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String l : need) sb.append(l).append('\n');
        File out = new File(files.override.getParentFile(), "voice-queue.txt");
        try {
            writeAtomic(out, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Fail ignored) {
        }
    }

    // ---- uploads ----

    // Decode, orient, shrink and re-encode: strips EXIF/GPS and anything smuggled.
    private String storeImage(byte[] bytes) {
        if (bytes.length > MAX_IMAGE) throw new Fail(413, "image too large (12 MB max)");
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
        String mt = o.outMimeType == null ? "" : o.outMimeType;
        if (!Arrays.asList("image/jpeg", "image/png", "image/gif", "image/webp").contains(mt) || o.outWidth <= 0) {
            throw new Fail(415, "not a JPEG, PNG, GIF or WebP image");
        }
        if ((long) o.outWidth * o.outHeight > 40_000_000L) throw new Fail(413, "image too large (40 megapixels max)");
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= IMAGE_EDGE) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        Bitmap im = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, d);
        if (im == null) throw new Fail(415, "image could not be read");

        int orient = 1;
        if (mt.equals("image/jpeg")) {
            try {
                orient = new ExifInterface(new ByteArrayInputStream(bytes))
                        .getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
            } catch (IOException ignored) {
            }
        }
        int w = im.getWidth(), h = im.getHeight();
        float k = Math.min(1f, IMAGE_EDGE / (float) Math.max(w, h));
        Matrix m = new Matrix();
        m.postScale(k, k);
        switch (orient) {
            case 2: m.postScale(-1, 1); break;
            case 3: m.postRotate(180); break;
            case 4: m.postScale(1, -1); break;
            case 5: m.postScale(-1, 1); m.postRotate(270); break;
            case 6: m.postRotate(90); break;
            case 7: m.postScale(-1, 1); m.postRotate(90); break;
            case 8: m.postRotate(270); break;
            default: break;
        }
        Bitmap out = Bitmap.createBitmap(im, 0, 0, w, h, m, true);
        String name = "media/" + hex(8) + ".webp";
        File f = new File(files.data, name);
        File tmp = new File(media, "." + f.getName() + ".part");
        try (FileOutputStream fo = new FileOutputStream(tmp)) {
            if (!out.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, fo)) throw new Fail(500, "image could not be saved");
        } catch (IOException e) {
            tmp.delete();
            throw new Fail(500, "image could not be saved");
        } finally {
            if (out != im) out.recycle();
            im.recycle();
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new Fail(500, "image could not be saved");
        }
        return name;
    }

    // Sniff the container and keep the file as it is (no ffmpeg here; playback stops at 10 s).
    private String storeSound(byte[] b) {
        if (b.length > MAX_SOUND) throw new Fail(413, "sound too large (15 MB max)");
        String head = new String(b, 0, Math.min(16, b.length), StandardCharsets.ISO_8859_1);
        boolean ok = head.startsWith("ID3") || head.startsWith("fLaC") || head.startsWith("OggS")
                || (head.startsWith("RIFF") && head.length() >= 12 && head.startsWith("WAVE", 8))
                || (b.length > 1 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0);
        if (!ok) throw new Fail(415, "not an MP3, FLAC, OGG or WAV file");
        String name = "media/" + hex(8) + ".mp3";
        writeAtomic(new File(files.data, name), b);
        return name;
    }

    private long mediaBytes() {
        long n = 0;
        File[] fs = media.listFiles();
        if (fs != null) for (File f : fs) if (f.isFile()) n += f.length();
        return n;
    }

    // Remove uploaded media that no wheel points at any more (older than an hour, so an upload
    // in an editor that hasn't saved yet survives).
    private void gcMedia() throws JSONException, IOException {
        Set<String> used = new HashSet<>();
        for (JSONObject w : allWheels()) {
            JSONArray items = w.getJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                for (String k : new String[]{"image", "sound"}) {
                    String v = it.optString(k);
                    if (!v.isEmpty()) used.add(v);
                }
            }
        }
        File[] fs = media.listFiles((d, name) -> name.endsWith(".webp") || name.endsWith(".mp3"));
        long cut = System.currentTimeMillis() - 3600_000L;
        if (fs != null) {
            for (File f : fs) {
                if (!used.contains("media/" + f.getName()) && f.lastModified() < cut) f.delete();
            }
        }
    }

    // ---- helpers ----

    private String hex(int bytes) {
        byte[] b = new byte[bytes];
        rng.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    private static Reply ok(JSONObject o) {
        return new Reply(200, o.toString());
    }

    private static Reply error(int code, String msg) {
        try {
            return new Reply(code, new JSONObject().put("error", msg).toString());
        } catch (JSONException e) {
            return new Reply(code, "{\"error\":\"error\"}");
        }
    }
}
