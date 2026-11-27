package org.cyberspace7.wom;

import android.content.Context;
import android.content.res.AssetManager;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Where every file the page asks for comes from. A path is looked up in three places, first hit
 * wins:
 *
 *   1. <external files>/www/PATH  the override folder, writable over plain adb, no root and no
 *                                 rebuild: /sdcard/Android/data/org.cyberspace7.wom/files/www/
 *                                 (new music, wallpapers, voice lines, even a patched js/…)
 *   2. <files>/wom/PATH           only for media/: pictures and sounds added in the Workshop
 *   3. assets/www/PATH            what the APK shipped: upstream/public/ + android/shim.js
 *
 * The same order applies to starter-wheels.json (override folder root, then assets/).
 */
final class Files {
    private static final Pattern SAFE = Pattern.compile("^(?:[A-Za-z0-9_][A-Za-z0-9._-]*/)*[A-Za-z0-9_][A-Za-z0-9._-]*$");
    private static final Map<String, String> TYPES = new HashMap<>();
    static {
        String[][] t = {
            {"html", "text/html"}, {"js", "text/javascript"}, {"mjs", "text/javascript"}, {"css", "text/css"},
            {"json", "application/json"}, {"txt", "text/plain"}, {"svg", "image/svg+xml"},
            {"woff2", "font/woff2"}, {"woff", "font/woff"}, {"ttf", "font/ttf"}, {"otf", "font/otf"},
            {"webp", "image/webp"}, {"png", "image/png"}, {"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"},
            {"gif", "image/gif"}, {"ico", "image/x-icon"},
            {"mp3", "audio/mpeg"}, {"ogg", "audio/ogg"}, {"oga", "audio/ogg"}, {"opus", "audio/ogg"},
            {"m4a", "audio/mp4"}, {"flac", "audio/flac"}, {"wav", "audio/wav"},
        };
        for (String[] p : t) TYPES.put(p[0], p[1]);
    }
    // the upstream Apache config's page policy (README: "Security")
    private static final String PAGE_CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; "
            + "media-src 'self'; font-src 'self'; connect-src 'self'; manifest-src 'self'; base-uri 'none'; "
            + "form-action 'self'; frame-ancestors 'self'; object-src 'none'";
    private static final String SHIM = "<script src=\"android/shim.js\"></script>\n";
    private static final String CSS = "<link rel=\"stylesheet\" href=\"android/app.css\">\n";
    final File override;  // may be null if external storage is unavailable
    final File data;      // wheels/, media/
    private final AssetManager assets;

    Files(Context c) {
        File ext = c.getExternalFilesDir(null);
        override = ext == null ? null : new File(ext, "www");
        if (override != null) override.mkdirs();
        data = new File(c.getFilesDir(), "wom");
        assets = c.getAssets();
    }

    WebResourceResponse serve(String path) {
        if (path == null) return notFound();
        path = path.replaceFirst("^/+", "");
        if (path.isEmpty()) path = "index.html";
        if (!SAFE.matcher(path).matches() || path.contains("..")) return notFound();
        if (path.startsWith("api/")) return notFound(); // the shim answers these
        try {
            InputStream in = open(path);
            if (in == null) return notFound();
            String type = type(path);
            if (path.equals("index.html")) in = inject(in);
            Map<String, String> h = new HashMap<>();
            h.put("Cache-Control", "no-cache");
            h.put("X-Content-Type-Options", "nosniff");
            if (path.startsWith("media/")) h.put("Content-Security-Policy", "default-src 'none'; sandbox");
            else if (type.equals("text/html")) h.put("Content-Security-Policy", PAGE_CSP);
            if (type.startsWith("audio/") && path.startsWith("media/")) type = sniffAudio(path, type);
            String enc = type.startsWith("text/") || type.endsWith("json") ? "utf-8" : null;
            return new WebResourceResponse(type, enc, 200, "OK", h, in);
        } catch (IOException e) {
            return notFound();
        }
    }

    /** First hit of override / data (media only) / assets, or null. */
    InputStream open(String path) throws IOException {
        File f = local(path);
        if (f != null) return new FileInputStream(f);
        try {
            return assets.open("www/" + path);
        } catch (IOException e) {
            return null;
        }
    }

    /** The file on disk for path (override or data), or null if only the APK has it. */
    File local(String path) {
        if (override != null) {
            File f = new File(override, path);
            if (f.isFile()) return f;
        }
        if (path.startsWith("media/")) {
            File f = new File(data, path);
            if (f.isFile()) return f;
        }
        return null;
    }

    boolean exists(String path) {
        if (local(path) != null) return true;
        try (InputStream in = assets.open("www/" + path)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** starter-wheels.json: the override folder's root, else the APK's. */
    InputStream starters() throws IOException {
        if (override != null) {
            File f = new File(override.getParentFile(), "starter-wheels.json");
            if (f.isFile()) return new FileInputStream(f);
        }
        return assets.open("starter-wheels.json");
    }

    // index.html as shipped, plus the shim before its first script (so it runs before the
    // modules) and the app stylesheet last in <head> (so it wins over css/wom.css).
    private static InputStream inject(InputStream in) throws IOException {
        String html = new String(readAll(in), StandardCharsets.UTF_8);
        html = insertBefore(html, "<script", SHIM);
        html = insertBefore(html, "</head>", CSS);
        return new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8));
    }

    private static String insertBefore(String html, String mark, String add) {
        int at = html.indexOf(mark);
        if (at < 0) at = html.indexOf("<body");
        return at < 0 ? add + html : html.substring(0, at) + add + html.substring(at);
    }

    // Workshop sounds are stored as uploaded (no ffmpeg on the phone) under a .mp3 name the
    // upstream format insists on; tell the media stack what they really are.
    private String sniffAudio(String path, String fallback) {
        byte[] h = new byte[12];
        try (InputStream in = open(path)) {
            if (in == null || in.read(h) < 12) return fallback;
        } catch (IOException e) {
            return fallback;
        }
        String s = new String(h, StandardCharsets.ISO_8859_1);
        if (s.startsWith("fLaC")) return "audio/flac";
        if (s.startsWith("OggS")) return "audio/ogg";
        if (s.startsWith("RIFF") && s.startsWith("WAVE", 8)) return "audio/wav";
        return "audio/mpeg";
    }

    static String type(String path) {
        int dot = path.lastIndexOf('.');
        String ext = dot < 0 ? "" : path.substring(dot + 1).toLowerCase(Locale.ROOT);
        String t = TYPES.get(ext);
        return t == null ? "application/octet-stream" : t;
    }

    static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            return i.readAllBytes();
        }
    }

    static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(),
                new ByteArrayInputStream(new byte[0]));
    }

    static WebResourceResponse forbidden() {
        return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", new HashMap<>(),
                new ByteArrayInputStream(new byte[0]));
    }
}
