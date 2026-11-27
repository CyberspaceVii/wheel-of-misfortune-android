// Wheel of Misfortune on Android: glue between the unmodified upstream page and the app.
// Served as android/shim.js and loaded by index.html before anything else (Files.java adds the
// <script> tag on the fly). Classic script on purpose: it has to run before the ES modules.
//
//   fetch('api/…')            → WomNative.api (Api.java), replies come back via __womApiDone
//   speechSynthesis            → Android TextToSpeech (the WebView has no Web Speech voices)
//   navigator.wakeLock         → FLAG_KEEP_SCREEN_ON
//   navigator.vibrate          → Android vibrator (short single pulses → tuned tick/click effects)
//   __womPause(true|false)     → the activity going to/coming back from the background:
//                                pauses <audio>/WebAudio so the music doesn't follow you out
//   __womBack()                → the system back gesture: closes the top dialog like Esc
//   .focus() on a text field   → ignored unless a tap asked for it (no surprise keyboard)
(() => {
  'use strict';
  const N = window.WomNative;
  if (!N) return;
  let seq = 0;

  // ---- the wheel API ---------------------------------------------------------------------
  const API = new URL('api/', location.href).href;
  const calls = new Map();
  const MAX_UPLOAD = 16 * 1024 * 1024;

  window.__womApiDone = (id, status, body) => {
    const done = calls.get(id);
    if (!done) return;
    calls.delete(id);
    done(new Response(body, { status, headers: { 'Content-Type': 'application/json' } }));
  };

  const fail = (status, error) =>
    new Response(JSON.stringify({ error }), { status, headers: { 'Content-Type': 'application/json' } });

  const base64 = (blob) => new Promise((resolve, reject) => {
    const r = new FileReader();
    r.onload = () => resolve(String(r.result).replace(/^data:[^,]*,/, ''));
    r.onerror = () => reject(r.error);
    r.readAsDataURL(blob);
  });

  const realFetch = window.fetch.bind(window);
  window.fetch = async (input, init = {}) => {
    const url = new URL(typeof input === 'string' || input instanceof URL ? input : input.url, location.href).href;
    if (!url.startsWith(API)) return realFetch(input, init);
    const method = String(init.method || (input instanceof Request ? input.method : 'GET')).toUpperCase();
    let body = init.body ?? '';
    if (body instanceof FormData) {
      const file = body.get('file');
      const up = { kind: String(body.get('kind') || '') };
      if (file instanceof Blob) {
        if (file.size > MAX_UPLOAD) return fail(413, 'file too large');
        up.name = file.name || '';
        up.type = file.type || '';
        try { up.data = await base64(file); } catch { return fail(400, 'upload failed'); }
      }
      body = JSON.stringify(up);
    } else if (typeof body !== 'string') {
      body = String(body);
    }
    return new Promise((resolve) => {
      const id = String(++seq);
      calls.set(id, resolve);
      N.api(id, method, url.slice(API.length), body);
    });
  };

  // ---- speech ----------------------------------------------------------------------------
  // Only the fallback: slots with a Piper line (item.voice) play that mp3 instead.
  const talking = new Map();
  window.__womSpeechDone = (id, ok) => {
    const u = talking.get(id);
    if (!u) return;
    talking.delete(id);
    const fn = ok ? u.onend : u.onerror;
    try { fn?.call(u, { type: ok ? 'end' : 'error', utterance: u }); } catch (e) { console.error(e); }
  };

  class Utterance extends EventTarget {
    constructor(text = '') {
      super();
      Object.assign(this, { text: String(text), lang: '', voice: null, rate: 1, pitch: 1, volume: 1, onend: null, onerror: null, onstart: null });
    }
  }
  // the name has to satisfy upstream's "female voice" pick in audio.js
  const VOICE = Object.freeze({ name: 'Android voice (female)', lang: 'en-GB', voiceURI: 'android-tts', localService: true, default: true });
  const synth = {
    get speaking() { return talking.size > 0; },
    pending: false,
    paused: false,
    getVoices: () => [VOICE],
    speak(u) {
      const id = String(++seq);
      talking.set(id, u);
      N.speak(id, String(u.text || ''), Number(u.rate) || 1, Number(u.pitch) || 1);
    },
    cancel() {
      const ids = [...talking.keys()];
      N.stopSpeaking();
      for (const id of ids) window.__womSpeechDone(id, false);
    },
    pause() {},
    resume() {},
    addEventListener() {},
    removeEventListener() {},
    onvoiceschanged: null,
  };
  try {
    Object.defineProperty(window, 'speechSynthesis', { value: synth, configurable: true, writable: true });
    Object.defineProperty(window, 'SpeechSynthesisUtterance', { value: Utterance, configurable: true, writable: true });
  } catch (e) {
    console.error('wom: speech shim failed', e);
  }

  // ---- screen wake lock --------------------------------------------------------------------
  const locks = new Set();
  const wakeLock = {
    async request(type = 'screen') {
      const s = new EventTarget();
      s.type = type;
      s.released = false;
      s.onrelease = null;
      s.release = async () => {
        if (s.released) return;
        s.released = true;
        locks.delete(s);
        if (!locks.size) N.keepAwake(false);
        const ev = new Event('release');
        s.dispatchEvent(ev);
        s.onrelease?.(ev);
      };
      locks.add(s);
      N.keepAwake(true);
      return s;
    },
  };
  try {
    Object.defineProperty(navigator, 'wakeLock', { value: wakeLock, configurable: true });
  } catch (e) {
    console.error('wom: wake lock shim failed', e);
  }

  // ---- vibration ---------------------------------------------------------------------------
  const vibrate = (p) => {
    const list = (Array.isArray(p) ? p : [p]).map((n) => Math.max(0, Math.round(Number(n) || 0)));
    N.vibrate(JSON.stringify(list));
    return true;
  };
  try {
    Object.defineProperty(navigator, 'vibrate', { value: vibrate, configurable: true, writable: true });
  } catch (e) {
    console.error('wom: vibrate shim failed', e);
  }

  // ---- background: pause everything that makes noise -----------------------------------------
  const playing = new Set();
  const contexts = new Set();
  let held = [];
  let heldCtx = [];
  let away = false;

  const play = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function (...a) {
    if (!playing.has(this)) {
      playing.add(this);
      this.addEventListener('ended', () => playing.delete(this), { once: true });
    }
    if (away) { held.push(this); return Promise.resolve(); } // resumes when we're back
    return play.apply(this, a);
  };

  for (const name of ['AudioContext', 'webkitAudioContext']) {
    const AC = window[name];
    if (!AC) continue;
    window[name] = class extends AC {
      constructor(...a) {
        super(...a);
        contexts.add(this);
      }
    };
  }

  window.__womPause = (on) => {
    if (on === away) return;
    away = on;
    if (on) {
      held = [];
      heldCtx = [];
      for (const m of playing) if (!m.paused && !m.ended) { m.pause(); held.push(m); }
      for (const c of contexts) if (c.state === 'running') { c.suspend(); heldCtx.push(c); }
    } else {
      for (const m of held) play.call(m).catch(() => {});
      for (const c of heldCtx) c.resume().catch(() => {});
      held = [];
      heldCtx = [];
    }
  };

  // ---- no keyboard nobody asked for -------------------------------------------------------
  // Upstream focuses the first name field for keyboard users. A phone browser ignores focus
  // that no tap asked for; the WebView opens the soft keyboard for it. Do what the browser does.
  if (matchMedia('(pointer: coarse)').matches) {
    const focus = HTMLElement.prototype.focus;
    HTMLElement.prototype.focus = function (...a) {
      const typing = /^(INPUT|TEXTAREA|SELECT)$/.test(this.tagName) || this.isContentEditable;
      if (typing && !navigator.userActivation?.isActive) return;
      return focus.apply(this, a);
    };
  }

  // ---- back --------------------------------------------------------------------------------
  window.__womBack = () => {
    const open = [...document.querySelectorAll('dialog[open]')];
    const d = open[open.length - 1];
    if (!d) return false;
    const ev = new Event('cancel', { cancelable: true });
    d.dispatchEvent(ev);
    if (!ev.defaultPrevented) d.close();
    return true;
  };
})();
