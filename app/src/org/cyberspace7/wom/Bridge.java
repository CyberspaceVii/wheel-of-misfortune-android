package org.cyberspace7.wom;

import android.media.AudioAttributes;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * window.WomNative, used only by android/shim.js. Only our own origin is ever loaded in the
 * WebView (MainActivity refuses to navigate anywhere else), so the page is the only caller.
 *
 * API calls run one at a time on a worker thread (which also serialises every write to the
 * wheel store) and answer through window.__womApiDone(id, status, body).
 */
final class Bridge {
    private final MainActivity activity;
    private final WebView web;
    private final Api api;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    private volatile boolean ttsReady;

    Bridge(MainActivity activity, WebView web, Files files) {
        this.activity = activity;
        this.web = web;
        this.api = new Api(files);
        tts = new TextToSpeech(activity.getApplicationContext(), st -> {
            if (st != TextToSpeech.SUCCESS) return;
            pickVoice();
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) {}
                @Override public void onDone(String id) { speechDone(id, true); }
                @Override @SuppressWarnings("deprecation") public void onError(String id) { speechDone(id, false); }
                @Override public void onError(String id, int code) { speechDone(id, false); }
                @Override public void onStop(String id, boolean interrupted) { speechDone(id, false); }
            });
            ttsReady = true;
        });
    }

    // ---- the wheel API (server/api.php, on the phone) ----

    @JavascriptInterface
    public void api(String id, String method, String path, String body) {
        worker.execute(() -> {
            Api.Reply r = api.handle(method, path, body);
            js("window.__womApiDone(" + JSONObject.quote(id) + "," + r.status + "," + JSONObject.quote(r.body) + ")");
        });
    }

    // ---- speech: the fallback for slot names that have no Piper line yet ----

    // Upstream asks the browser for a female English voice; Android voices carry no gender, so
    // prefer en-GB (Piper's voice is British) and Google's known female en-GB voices.
    private void pickVoice() {
        Locale want = Locale.UK;
        if (tts.isLanguageAvailable(want) < TextToSpeech.LANG_AVAILABLE) want = Locale.US;
        tts.setLanguage(want);
        Voice best = null;
        int bestScore = -1;
        try {
            for (Voice v : tts.getVoices()) {
                if (!v.getLocale().getLanguage().equals("en")) continue;
                String n = v.getName().toLowerCase(Locale.ROOT);
                int score = 0;
                if (v.getLocale().getCountry().equals(want.getCountry())) score += 4;
                if (!v.isNetworkConnectionRequired()) score += 2;
                if (n.contains("female") || n.matches(".*en-gb-x-gb[acg]-.*") || n.matches(".*en-us-x-(sfg|tpc|tpf)-.*")) score += 3;
                if (v.getFeatures() != null && v.getFeatures().contains("notInstalled")) score -= 10;
                if (score > bestScore) { best = v; bestScore = score; }
            }
        } catch (RuntimeException ignored) {
        }
        if (best != null) tts.setVoice(best);
    }

    @JavascriptInterface
    public void speak(String id, String text, double rate, double pitch) {
        if (!ttsReady || text == null || text.isEmpty()) {
            speechDone(id, false);
            return;
        }
        tts.setSpeechRate((float) rate);
        tts.setPitch((float) pitch);
        Bundle p = new Bundle();
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, p, id) != TextToSpeech.SUCCESS) speechDone(id, false);
    }

    @JavascriptInterface
    public void stopSpeaking() {
        if (ttsReady) tts.stop();
    }

    private void speechDone(String id, boolean ok) {
        js("window.__womSpeechDone && __womSpeechDone(" + JSONObject.quote(id) + "," + ok + ")");
    }

    // ---- vibration (navigator.vibrate) ----

    // The page's pattern, in navigator.vibrate's terms ([on, off, on, …] ms, or one number).
    // A single short pulse is a pin click: those map to the maker's tuned tick/click effects,
    // which cheap motors render far better than a raw 6–16 ms pulse. Media usage, so it follows
    // the phone's media-vibration setting rather than the touch-feedback one.
    @JavascriptInterface
    public void vibrate(String json) {
        Vibrator v = vibrator();
        if (v == null || !v.hasVibrator()) return;
        long[] p;
        try {
            org.json.JSONArray a = new org.json.JSONArray(json);
            p = new long[a.length()];
            for (int i = 0; i < p.length; i++) p[i] = Math.max(0, Math.min(10_000, a.getLong(i)));
        } catch (org.json.JSONException e) {
            return;
        }
        if (p.length == 0 || (p.length == 1 && p[0] == 0)) {
            v.cancel();
            return;
        }
        VibrationEffect fx;
        if (p.length == 1) {
            long ms = p[0];
            fx = ms <= 8 ? VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                    : ms <= 12 ? VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
                    : ms <= 20 ? VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
                    : VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE);
        } else {
            long[] t = new long[p.length + 1]; // Android's waveform starts with an "off" span
            System.arraycopy(p, 0, t, 1, p.length);
            fx = VibrationEffect.createWaveform(t, -1);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            v.vibrate(fx, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA));
        } else {
            v.vibrate(fx, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).build());
        }
    }

    private Vibrator vibrator() {
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager m = activity.getSystemService(VibratorManager.class);
            return m == null ? null : m.getDefaultVibrator();
        }
        return activity.getSystemService(Vibrator.class);
    }

    // ---- screen wake lock (navigator.wakeLock) ----

    @JavascriptInterface
    public void keepAwake(boolean on) {
        ui.post(() -> activity.keepAwake(on));
    }

    private void js(String code) {
        ui.post(() -> web.evaluateJavascript(code, null));
    }

    void close() {
        worker.shutdown();
        if (tts != null) tts.shutdown();
    }
}
