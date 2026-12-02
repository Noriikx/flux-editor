/* Flux for Android — stands in for the PC side of Flux (preload.js + main.js).
   The editor calls window.flux.* exactly like on the PC; here those calls go to the phone (window.FluxNative, Java)
   or are done right here in the page. Loaded before the editor's own scripts. */
(() => {
  'use strict';
  const N = window.FluxNative;
  if (!N) return;
  const G = window.__FLUX_GEN || {}; // functions copied from the PC app at build time (android-gen.js)
  const VERSION = (window.__FLUX_ANDROID && window.__FLUX_ANDROID.version) || '0.0.0';
  const ORIGIN = location.origin;
  const ROOT = N.dataDir(), CACHE = N.cacheDir();
  const join = (...p) => p.join('/').replace(/\/{2,}/g, '/');
  const projectsDir = join(ROOT, 'projects'), trashDir = join(projectsDir, 'trash');
  const mediaDir = (f) => { const d = join(ROOT, 'media', safeName(f || 'files')); N.fsMkdir(d); return d; };
  const safeName = (s) => String(s || 'file').replace(/[\\/:*?"<>|\x00-\x1f]+/g, '_').slice(0, 150);
  const safeId = (id) => String(id || '').replace(/[^\w-]/g, '');
  const J = (s) => { if (s == null) return null; try { return JSON.parse(s); } catch { return null; } };
  N.fsMkdir(projectsDir); N.fsMkdir(trashDir);

  /* ---- talking to the phone ---- */
  let seq = 0;
  const waits = new Map(), progs = new Map();
  window.__fluxCb = (id, err, val) => { const w = waits.get(id); if (!w) return; waits.delete(id); progs.delete(id); if (err) w.reject(new Error(err)); else w.resolve(val); };
  window.__fluxProg = (id, stage, v) => { const f = progs.get(id); if (f) try { f(stage, v); } catch {} };
  const call = (method, args, onProg) => new Promise((resolve, reject) => {
    const id = 'c' + (++seq);
    waits.set(id, { resolve, reject });
    if (onProg) progs.set(id, onProg);
    try { N[method](id, ...(args || [])); } catch (e) { waits.delete(id); progs.delete(id); reject(e); }
  });
  const ev = {};
  const on = (k) => (cb) => { (ev[k] = ev[k] || []).push(cb); };
  const emit = (k, v) => { for (const f of ev[k] || []) { try { f(v); } catch (e) { console.warn(e); } } };

  // binary → base64 for the bridge (in pieces, so big buffers don't blow up the stack)
  function b64(buf) {
    const u = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
    let s = '';
    for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000));
    return btoa(s);
  }
  // a file on the phone as a web address the editor can load (videos seek properly)
  const isWeb = (p) => /^(https?:|blob:|data:)/i.test(String(p || ''));
  const fsUrl = (p) => (isWeb(p) ? p : ORIGIN + '/fs/' + encodeURIComponent(String(p)));
  const fetchBuf = async (p) => { const r = await fetch(fsUrl(p)); if (!r.ok) throw new Error('read failed'); return r.arrayBuffer(); };
  const http = async (url, opt = {}) => {
    const r = await call('http', [opt.method || 'GET', url, opt.headers ? JSON.stringify(opt.headers) : '', opt.body || '']);
    return r;
  };
  const getJSON = async (url) => { const r = await http(url); if (r.status >= 400) throw new Error('HTTP ' + r.status); return JSON.parse(r.text); };
  function uniquePath(dir, name) {
    const m = /^(.*?)(\.[^.]*)?$/.exec(name), base = m[1], ext = m[2] || '';
    let p = join(dir, name), i = 2;
    while (N.fsExists(p)) p = join(dir, `${base} (${i++})${ext}`);
    return p;
  }

  /* ---- projects (saved automatically, like on the PC) ---- */
  const TRASH_DAYS = 30, PROJECT_EXTS = ['.json', '.jpg', '.versions.json'];
  const list = (d) => J(N.fsList(d)) || [];
  const thumbUrl = (p, mtime) => fsUrl(p) + '?t=' + (mtime || 0);
  function writeProject(id, data) { return N.fsWrite(join(projectsDir, safeId(id) + '.json'), JSON.stringify(data)); }
  function projectsList() {
    const files = list(projectsDir), names = new Set(files.map((f) => f.name)), out = [];
    for (const f of files) {
      if (f.dir) continue;
      if (f.name.endsWith('.versions.json')) { if (!names.has(f.name.replace(/\.versions\.json$/, '.json'))) N.fsDelete(join(projectsDir, f.name)); continue; }
      if (!f.name.endsWith('.json')) continue;
      const data = J(N.fsRead(join(projectsDir, f.name)));
      if (!data) continue;
      const id = f.name.slice(0, -5), jpg = files.find((x) => x.name === id + '.jpg');
      out.push({ id, name: data.name, aspect: data.aspect, updatedAt: data.updatedAt, createdAt: data.createdAt, duration: data.duration || 0, clips: (data.clips || []).length,
        thumb: jpg ? thumbUrl(join(projectsDir, id + '.jpg'), jpg.mtime) : null, shared: !!data.collab });
    }
    return out;
  }
  function purgeTrashed(id) { let ok = true; for (const ext of [...PROJECT_EXTS, '.deleted']) { if (!N.fsDelete(join(trashDir, id + ext))) ok = false; } return ok; }
  function trashList() {
    const now = Date.now(), out = [], files = list(trashDir);
    for (const f of files) {
      if (!f.name.endsWith('.json') || f.name.endsWith('.versions.json')) continue;
      const id = f.name.slice(0, -5);
      let deletedAt = +(N.fsRead(join(trashDir, id + '.deleted')) || 0);
      if (!deletedAt) { deletedAt = now; N.fsWrite(join(trashDir, id + '.deleted'), String(now)); }
      if (now - deletedAt > TRASH_DAYS * 864e5) { purgeTrashed(id); continue; }
      const data = J(N.fsRead(join(trashDir, f.name)));
      if (!data) continue;
      const jpg = files.find((x) => x.name === id + '.jpg');
      out.push({ id, name: data.name, aspect: data.aspect, updatedAt: data.updatedAt, duration: data.duration || 0, deletedAt, daysLeft: Math.max(0, Math.ceil(TRASH_DAYS - (now - deletedAt) / 864e5)),
        thumb: jpg ? thumbUrl(join(trashDir, id + '.jpg'), jpg.mtime) : null });
    }
    return out.sort((a, b) => b.deletedAt - a.deletedAt);
  }

  /* ---- export: the editor encodes the frames; the phone makes the MP4 ---- */
  let exportName = 'Flux video.mp4', lastExport = null;

  /* ---- sound helpers ---- */
  async function pcm(file, start, dur, speed, rate, channels) {
    const p = await call('audioExtract', [String(file), +start || 0, +dur || 0, +speed || 1, rate, channels]);
    if (!p) return null;
    try { return await fetchBuf(p); } finally { N.fsDelete(p); }
  }

  /* ---- speech to text and translation: run in a background worker (Whisper / Opus-MT, on the phone) ---- */
  let ml = null, mlSeq = 0;
  const mlWait = new Map();
  function mlWorker() {
    if (ml) return ml;
    ml = new Worker('android-ml-worker.js', { type: 'module' });
    ml.onmessage = (e) => {
      const m = e.data, w = mlWait.get(m.id);
      if (!w) return;
      if (m.type === 'progress') { w.prog && w.prog(m); return; }
      mlWait.delete(m.id);
      if (m.ok) w.resolve(m); else w.reject(new Error(m.error || 'failed'));
    };
    ml.onerror = (e) => { for (const w of mlWait.values()) w.reject(new Error(e.message || 'The AI helper stopped')); mlWait.clear(); ml = null; };
    return ml;
  }
  const mlCall = (msg, transfer, prog) => new Promise((resolve, reject) => {
    const id = ++mlSeq;
    mlWait.set(id, { resolve, reject, prog });
    mlWorker().postMessage({ ...msg, id }, transfer || []);
  });
  const TR_FROM_EN = { es: 'en-es', fr: 'en-fr', de: 'en-de', it: 'en-it', pt: 'en-ROMANCE', ro: 'en-ro', ru: 'en-ru', uk: 'en-uk', nl: 'en-nl', sv: 'en-sv', da: 'en-da', fi: 'en-fi',
    cs: 'en-cs', hu: 'en-hu', ar: 'en-ar', hi: 'en-hi', id: 'en-id', vi: 'en-vi', zh: 'en-zh', ja: 'en-jap' };
  const TR_TO_EN = { es: 'es-en', fr: 'fr-en', de: 'de-en', it: 'it-en', pt: 'ROMANCE-en', ro: 'ROMANCE-en', ru: 'ru-en', uk: 'uk-en', nl: 'nl-en', sv: 'sv-en', da: 'da-en', fi: 'fi-en',
    cs: 'cs-en', hu: 'hu-en', ar: 'ar-en', hi: 'hi-en', id: 'id-en', vi: 'vi-en', zh: 'zh-en', ja: 'ja-en', ko: 'ko-en', pl: 'pl-en', tr: 'tr-en', th: 'th-en' };

  /* ---- text to speech: the phone's voices, then the same clean-up as the PC app ---- */
  // a Buffer-like view, so the PC app's own word-timing code runs unchanged
  function bufView(ab) {
    const u = new Uint8Array(ab), dv = new DataView(u.buffer, u.byteOffset, u.byteLength);
    return {
      length: u.length,
      toString: (enc, a, b) => String.fromCharCode.apply(null, u.subarray(a, b)),
      readUInt32LE: (o) => dv.getUint32(o, true),
      readInt16LE: (o) => dv.getInt16(o, true),
      subarray: (a, b) => bufView(u.slice(a, b).buffer)
    };
  }
  function wav16(samples, rate) {
    const n = samples.length, buf = new ArrayBuffer(44 + n * 2), dv = new DataView(buf);
    const w = (o, s) => { for (let i = 0; i < s.length; i++) dv.setUint8(o + i, s.charCodeAt(i)); };
    w(0, 'RIFF'); dv.setUint32(4, 36 + n * 2, true); w(8, 'WAVE'); w(12, 'fmt ');
    dv.setUint32(16, 16, true); dv.setUint16(20, 1, true); dv.setUint16(22, 1, true); dv.setUint32(24, rate, true); dv.setUint32(28, rate * 2, true);
    dv.setUint16(32, 2, true); dv.setUint16(34, 16, true); w(36, 'data'); dv.setUint32(40, n * 2, true);
    for (let i = 0; i < n; i++) dv.setInt16(44 + i * 2, Math.max(-32768, Math.min(32767, Math.round(samples[i] * 32767))), true);
    return buf;
  }
  // removes rumble and hiss, evens the level and adds a hint of room - like the PC app's voice polish
  async function polishVoice(ab) {
    const AC = window.OfflineAudioContext;
    const tmp = new AC(1, 1, 48000);
    const src0 = await tmp.decodeAudioData(ab.slice(0));
    const len = Math.ceil(src0.duration * 48000) + 4800;
    const ctx = new AC(1, len, 48000);
    const s = ctx.createBufferSource(); s.buffer = src0;
    const hp = ctx.createBiquadFilter(); hp.type = 'highpass'; hp.frequency.value = 75;
    const lp = ctx.createBiquadFilter(); lp.type = 'lowpass'; lp.frequency.value = 12500;
    const warm = ctx.createBiquadFilter(); warm.type = 'peaking'; warm.frequency.value = 180; warm.Q.value = 1; warm.gain.value = 1.5;
    const pres = ctx.createBiquadFilter(); pres.type = 'peaking'; pres.frequency.value = 3200; pres.Q.value = 1.2; pres.gain.value = 1.2;
    const ess = ctx.createBiquadFilter(); ess.type = 'peaking'; ess.frequency.value = 7000; ess.Q.value = 2; ess.gain.value = -2.5;
    const comp = ctx.createDynamicsCompressor(); comp.threshold.value = -21; comp.ratio.value = 2.2; comp.attack.value = 0.01; comp.release.value = 0.14; comp.knee.value = 6;
    const dry = ctx.createGain(); dry.gain.value = 1;
    const d1 = ctx.createDelay(0.1), d2 = ctx.createDelay(0.1), g1 = ctx.createGain(), g2 = ctx.createGain();
    d1.delayTime.value = 0.014; d2.delayTime.value = 0.027; g1.gain.value = 0.07; g2.gain.value = 0.04;
    s.connect(hp); hp.connect(lp); lp.connect(warm); warm.connect(pres); pres.connect(ess); ess.connect(comp);
    comp.connect(dry); comp.connect(d1); comp.connect(d2); d1.connect(g1); d2.connect(g2);
    dry.connect(ctx.destination); g1.connect(ctx.destination); g2.connect(ctx.destination);
    s.start();
    const out = await ctx.startRendering();
    const x = out.getChannelData(0);
    // trim the tail silence we added, then set a normal loudness (about -16 LUFS, peaks under -1.5 dB)
    let end = x.length; while (end > 0 && Math.abs(x[end - 1]) < 1e-4) end--;
    const y = x.subarray(0, Math.max(1, Math.min(x.length, end + 2400)));
    let sum = 0, peak = 0;
    for (let i = 0; i < y.length; i++) { sum += y[i] * y[i]; const a = Math.abs(y[i]); if (a > peak) peak = a; }
    const rms = Math.sqrt(sum / Math.max(1, y.length)) || 1e-6;
    const gain = Math.min(Math.pow(10, -18.5 / 20) / rms, Math.pow(10, -1.5 / 20) / Math.max(peak, 1e-6));
    const z = new Float32Array(y.length);
    for (let i = 0; i < y.length; i++) z[i] = y[i] * gain;
    return wav16(z, 48000);
  }

  /* ---- the copyright check uses the PC app's own rules (copied in at build time) ---- */
  const copyrightVerdict = G.copyrightVerdict || (() => ({ v: 'unknown', why: '' }));

  /* ================= window.flux (same names as the PC app) ================= */
  const flux = {
    // media
    openMedia: async () => (await call('pickMedia', [true, ''])) || [],
    pathForFile: () => null,
    mediaUrl: (p) => fsUrl(p),
    playUrl: (p) => fsUrl(p),
    fileExists: async (p) => !!N.fsExists(String(p || '')),
    copyrightCheck: async (p) => {
      try {
        const tags = await call('mediaTags', [String(p)]);
        const info = J(N.fsInfo(String(p))) || {};
        return copyrightVerdict(tags || {}, info.name || String(p).split('/').pop());
      } catch { return { v: 'unknown', why: '' }; }
    },
    saveMediaFile: async ({ folder, name, dataUrl, data }) => {
      const p = uniquePath(mediaDir(folder), safeName(name));
      const body = dataUrl ? String(dataUrl).split(',')[1] : b64(data);
      if (!N.fsWriteB64(p, body, false)) throw new Error('Couldn’t save the file');
      return p;
    },

    // projects
    projectsList: async () => projectsList(),
    projectLoad: async (id) => J(N.fsRead(join(projectsDir, safeId(id) + '.json'))),
    projectSave: async (id, data, thumb) => {
      writeProject(id, data);
      if (thumb) N.fsWriteB64(join(projectsDir, safeId(id) + '.jpg'), String(thumb).split(',')[1], false);
      return true;
    },
    projectSaveSync: (id, data) => { try { return writeProject(id, data); } catch { return false; } },
    projectDelete: async (id) => { let ok = true; for (const ext of PROJECT_EXTS) if (!N.fsDelete(join(projectsDir, safeId(id) + ext))) ok = false; return ok; },
    projectTrash: async (id) => {
      id = safeId(id); if (!id || !N.fsExists(join(projectsDir, id + '.json'))) return false;
      for (const ext of PROJECT_EXTS) { const f = join(projectsDir, id + ext); if (N.fsExists(f)) N.fsMove(f, join(trashDir, id + ext)); }
      N.fsWrite(join(trashDir, id + '.deleted'), String(Date.now()));
      return true;
    },
    trashList: async () => trashList(),
    trashRestore: async (id) => {
      id = safeId(id); if (!id || !N.fsExists(join(trashDir, id + '.json'))) return false;
      let newId = id; while (N.fsExists(join(projectsDir, newId + '.json'))) newId = id + Math.random().toString(36).slice(2, 6);
      for (const ext of PROJECT_EXTS) { const f = join(trashDir, id + ext); if (N.fsExists(f)) N.fsMove(f, join(projectsDir, newId + ext)); }
      if (newId !== id) { const p = join(projectsDir, newId + '.json'), d = J(N.fsRead(p)); if (d) { d.id = newId; N.fsWrite(p, JSON.stringify(d)); } }
      N.fsDelete(join(trashDir, id + '.deleted'));
      return newId;
    },
    trashPurge: async (id) => purgeTrashed(safeId(id)),
    trashEmpty: async () => { let ok = true; for (const f of list(trashDir)) if (!N.fsDelete(join(trashDir, f.name))) ok = false; return ok; },
    saveProject: async ({ data }) => call('saveDocument', [safeName((data && data.name) || 'My Flux Project') + '.flux', 'application/octet-stream', JSON.stringify(data, null, 2), '']),
    openProject: async () => { const r = await call('pickText', []); if (!r) return null; return { path: r.path, data: JSON.parse(r.text) }; },

    // music
    musicCatalog: async () => {
      const cache = join(CACHE, 'incompetech.json');
      const info = J(N.fsInfo(cache));
      if (info && info.exists && Date.now() - info.mtime < 24 * 3600 * 1000) { const d = J(N.fsRead(cache)); if (d) return d; }
      try { const d = await getJSON('https://incompetech.com/music/royalty-free/pieces.json'); N.fsWrite(cache, JSON.stringify(d)); return d; }
      catch (e) { const d = J(N.fsRead(cache)); if (d) return d; throw e; }
    },
    musicArchiveSearch: async ({ q, page }) => {
      const PD = 'mediatype:audio AND licenseurl:*publicdomain* AND collection:(musopen OR georgeblood OR 78rpm OR audio_music OR netlabels)' +
        ' AND -collection:(librivoxaudio OR audio_bookspoetry OR oldtimeradio OR podcasts OR radioprograms OR audio_religion)' +
        ' AND -subject:(audiobook OR librivox OR podcast OR poetry OR speech OR lecture OR radio OR story)' +
        ' AND -title:(chapter OR audiobook OR librivox OR episode)';
      const fields = ['identifier', 'title', 'creator', 'licenseurl'].map((f) => 'fl[]=' + f).join('&');
      const j = await getJSON(`https://archive.org/advancedsearch.php?q=${encodeURIComponent(`(${q}) AND ${PD}`)}&${fields}&sort[]=downloads+desc&rows=30&page=${page || 1}&output=json`);
      if (!j.response) throw new Error('search failed');
      return { total: j.response.numFound, items: j.response.docs.map((d) => ({ id: d.identifier, title: Array.isArray(d.title) ? d.title[0] : d.title, creator: Array.isArray(d.creator) ? d.creator.join(', ') : d.creator, license: d.licenseurl })) };
    },
    musicArchiveTracks: async (id) => {
      const j = await getJSON('https://archive.org/metadata/' + encodeURIComponent(id));
      return (j.files || []).filter((f) => /mp3/i.test(f.format || '') || /\.mp3$/i.test(f.name || '')).filter((f) => !/_64kb|_vbr\.m3u/i.test(f.name))
        .map((f) => ({ name: f.name, title: f.title || String(f.name).replace(/^.*\//, '').replace(/\.[^.]+$/, ''), length: f.length, url: `https://archive.org/download/${encodeURIComponent(id)}/${f.name.split('/').map(encodeURIComponent).join('/')}` }));
    },
    musicDownload: async ({ url, name }) => {
      const u = new URL(url);
      if (!['incompetech.com', 'archive.org'].some((h) => u.hostname === h || u.hostname.endsWith('.' + h))) throw new Error('Unknown music source');
      return call('download', [url, join(mediaDir('music'), safeName(name)), '']);
    },

    // window (the phone has no windows)
    toggleFullscreen: async () => false,
    isFullscreen: async () => false,
    minimize: async () => {},
    setStartFullscreen: async () => {},
    onFullscreenChange: () => {},
    quit: async () => {},

    // export & saving pictures
    saveSnapshot: async (dataUrl) => call('saveB64ToGallery', [String(dataUrl).split(',')[1], 'Flux frame ' + Date.now() + '.png', 'image/png']),
    saveThumbnail: async (o) => {
      const url = String(o.png || o.jpg || ''), jpg = !o.png;
      return call('saveB64ToGallery', [url.split(',')[1], safeName(o.name || 'Thumbnail') + (jpg ? '.jpg' : '.png'), jpg ? 'image/jpeg' : 'image/png']);
    },
    translate: async ({ texts, from, to }) => {
      const send = (v) => emit('translate', v);
      try {
        from = String(from || 'en'); to = String(to || '');
        if (from === to) return { texts };
        const steps = [];
        if (from !== 'en') { if (!TR_TO_EN[from]) return { error: 'Flux can’t translate from that language yet.' }; steps.push([TR_TO_EN[from], null]); }
        if (to !== 'en') { if (!TR_FROM_EN[to]) return { error: 'Flux can’t translate into that language yet.' }; steps.push([TR_FROM_EN[to], TR_FROM_EN[to] === 'en-ROMANCE' ? '>>' + to + '<< ' : null]); }
        let cur = (texts || []).map((t) => String(t || ''));
        for (let k = 0; k < steps.length; k++) {
          const [pair, prefix] = steps[k];
          send({ stage: 'model', value: 0, step: k + 1, steps: steps.length });
          const out = [];
          for (let i = 0; i < cur.length; i += 8) {
            const part = cur.slice(i, i + 8);
            const idx = part.map((t, j) => (t.trim() ? j : -1)).filter((j) => j >= 0);
            const arr = part.map(() => '');
            if (idx.length) {
              const r = await mlCall({ type: 'translate', pair, texts: idx.map((j) => (prefix || '') + part[j]) }, null, (m) => send({ stage: 'download', value: m.p, step: k + 1, steps: steps.length }));
              idx.forEach((j, n) => { arr[j] = r.texts[n] || ''; });
            }
            out.push(...arr);
            send({ stage: 'translate', value: Math.min(1, (i + part.length) / cur.length), step: k + 1, steps: steps.length });
          }
          cur = out;
        }
        return { texts: cur };
      } catch (err) { return { error: 'Translation didn’t work: ' + (err.message || err) }; }
    },
    onTranslateProgress: on('translate'),
    saveSubtitles: async ({ name, text }) => call('saveDocument', [safeName(name || 'Subtitles') + '.srt', 'application/x-subrip', '﻿' + String(text || ''), '']),
    exportChoose: async ({ name }) => { exportName = safeName((name || 'Flux video').trim() || 'Flux video') + '.mp4'; return exportName; },
    exp2Begin: async () => ({ ok: !!N.muxBegin() }),
    exp2Video: async (buf) => { if (!N.muxVideo(b64(buf))) throw new Error('Saving the video failed (out of space?)'); return true; },
    exp2Audio: async (buf) => { if (!N.muxAudio(b64(buf))) throw new Error('Saving the sound failed (out of space?)'); return true; },
    exp2Finish: async ({ fps, quality, duration, w, h }) => {
      N.keepAwake(true);
      try {
        const r = await call('muxFinish', [JSON.stringify({ name: exportName, fps, quality, duration, w, h })], (stage, v) => { if (v != null) emit('exp2', v); });
        lastExport = r;
        return { ok: true, path: r.uri || r.path, file: r.path, android: true, name: r.name };
      } catch (e) { return { ok: false, error: e.message === 'cancelled' ? 'cancelled' : 'Saving the video failed.\n' + e.message }; }
      finally { N.keepAwake(false); }
    },
    exp2Direct: async () => ({ ok: false, error: 'Not on phones' }),
    exp2Cancel: async () => { N.muxCancel(); return true; },
    onExp2Progress: on('exp2'),
    audioExtract: async ({ file, start, dur, speed }) => pcm(file, start, dur, speed, 48000, 2),
    showInFolder: async (p) => { N.share(String(p || (lastExport && lastExport.uri) || ''), 'video/mp4'); },

    // time machine
    versionsList: async (id) => J(N.fsRead(join(projectsDir, safeId(id) + '.versions.json'))) || [],
    versionsAdd: async (id, version) => {
      const f = join(projectsDir, safeId(id) + '.versions.json');
      let l = J(N.fsRead(f)) || [];
      l.push(version);
      if (l.length > 40) l = l.slice(-40);
      N.fsWrite(f, JSON.stringify(l));
      return l.length;
    },

    // AI Editor (your own Anthropic key)
    aiChat: async ({ key, model, system, messages }) => {
      const r = await http('https://api.anthropic.com/v1/messages', { method: 'POST', headers: { 'content-type': 'application/json', 'x-api-key': key, 'anthropic-version': '2023-06-01' }, body: JSON.stringify({ model, max_tokens: 2500, system, messages }) });
      const j = J(r.text) || {};
      if (r.status >= 400) return { error: (j.error && j.error.message) || ('HTTP ' + r.status) };
      return { text: (j.content || []).filter((b) => b.type === 'text').map((b) => b.text).join('\n') };
    },

    // speech to text (captions)
    transcribe: async ({ file, start, end, model, language }) => {
      const send = (v) => emit('asr', v);
      try {
        send({ stage: 'audio', value: 0 });
        const ab = await pcm(file, start || 0, end > start ? end - (start || 0) : 0, 1, 16000, 1);
        if (!ab || ab.byteLength < 64) return { words: [] };
        send({ stage: 'download', value: 0 });
        const audio = new Float32Array(ab);
        const size = ['tiny', 'base', 'small'].includes(model) ? model : 'base';
        let listening = false;
        const r = await mlCall({ type: 'asr', size, language: language && language !== 'auto' ? language : null, audio }, [audio.buffer], (m) => {
          if (m.stage === 'listen') { if (!listening) { listening = true; send({ stage: 'listen', value: 0 }); } }
          else send({ stage: 'download', value: m.p });
        });
        const words = [];
        for (const ch of r.chunks || []) {
          const [s, e2] = ch.timestamp || [0, 0];
          const text = String(ch.text || '').trim();
          if (!text) continue;
          const end2 = e2 == null ? s + 0.5 : e2;
          if (r.wordLevel) { words.push({ w: text, s, e: end2 }); continue; }
          const parts = text.split(/\s+/), total = parts.reduce((a, w) => a + w.length + 1, 0);
          let t = s;
          for (const w of parts) { const d = ((end2 - s) * (w.length + 1)) / total; words.push({ w, s: t, e: t + d }); t += d; }
        }
        send({ stage: 'done', value: 1 });
        return { words };
      } catch (err) { return { error: err.message || String(err) }; }
    },
    onTranscribeProgress: on('asr'),

    // text to speech
    ttsStatus: async () => {
      let names = [];
      try { names = await call('ttsVoices', []); } catch (e) { return { ready: false, supported: false, engineSize: 0, voices: {}, error: e.message }; }
      const voices = {};
      for (const v of names || []) voices[v.id] = { installed: true, size: 0, license: 'Phone voice' + (v.network ? ' (needs internet)' : '') };
      return { ready: true, supported: true, engineSize: 0, voices };
    },
    ttsInstall: async () => ({ ok: true }),
    onTtsProgress: on('tts'),
    ttsSpeak: async ({ text, voice, rate, preview }) => {
      const clean = (G.ttsTidy || ((t) => String(t || '').trim()))(text);
      if (!clean) return { error: 'Type something first' };
      const raw = join(CACHE, 'tts-raw-' + Date.now() + '.wav');
      try {
        await call('ttsSpeak', [clean, String(voice || 'ava'), +rate || 1, raw]);
        let ab = await fetchBuf(raw);
        try { ab = await polishVoice(ab); } catch (e) { console.warn('voice polish', e); }
        const out = preview ? join(CACHE, 'tts-preview-' + voice + '.wav') : uniquePath(mediaDir('voices'), safeName('Voice - ' + clean.slice(0, 40)) + '.wav');
        N.fsWriteB64(out, b64(ab), false);
        let words = [], duration = 0;
        try { ({ words, duration } = G.ttsWordTimes(bufView(ab), clean)); } catch (x) { console.warn('tts timing', x); }
        return { path: out, words, duration };
      } catch (e) { return { error: e.message || 'The voice could not be made' }; }
      finally { N.fsDelete(raw); }
    },

    // waveforms and timeline pictures
    mediaPeaks: async (file) => { try { return await call('peaks', [String(file)]); } catch { return null; } },
    mediaStrip: async ({ file, duration, count }) => { try { return await call('strip', [String(file), +duration || 1, Math.round(count || 30)]); } catch { return null; } },
    mediaStripRange: async ({ file, start, len, iv }) => { try { return await call('stripRange', [String(file), +start || 0, +len, +iv]); } catch { return null; } },

    // licences / updates (updates come from the Play Store)
    licenseVerify: async () => ({ ok: false }),
    licenseActivate: async () => ({ error: 'Premium keys aren’t available yet.' }),
    licenseValidate: async () => ({ offline: true }),
    appVersion: async () => VERSION,
    platform: window.__FLUX_IOS ? 'ios' : 'android',
    openExternal: async (url) => { N.openUrl(String(url)); },
    openAdmin: async () => { N.openUrl('https://flux-editor.netlify.app/admin.html'); },
    templatePlaceholders: async () => [],
    onTemplateReview: () => {},

    // fonts from Google Fonts (downloaded once)
    fontGet: async ({ family, weights, cacheOnly }) => {
      try {
        const dir = join(ROOT, 'fonts'); N.fsMkdir(dir);
        const slug = String(family).toLowerCase().replace(/[^a-z0-9]+/g, '-');
        const manifest = join(dir, slug + '.json');
        const have = J(N.fsRead(manifest));
        if (have && have.length && have.every((f) => N.fsExists(f.file))) return { faces: have };
        if (cacheOnly) return { error: 'not downloaded' };
        const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36';
        const faces = [];
        const ws = (weights && weights.length ? weights : [400]).map(Number);
        for (const w of ws) {
          const r = await http(`https://fonts.googleapis.com/css2?family=${encodeURIComponent(family).replace(/%20/g, '+')}:wght@${w}&display=swap`, { headers: { 'User-Agent': UA } });
          if (r.status >= 400) { if (w === ws[0]) throw new Error('Font not found: ' + family); continue; }
          const re = /(?:\/\*\s*([\w-]+)\s*\*\/\s*)?@font-face\s*\{([^}]*)\}/g;
          let mm;
          while ((mm = re.exec(r.text))) {
            const sub = mm[1] || '', b = mm[2];
            const src = (/url\((https:[^)]+)\)/.exec(b) || [])[1], range = (/unicode-range:\s*([^;]+);/.exec(b) || [])[1] || '';
            if (!src || (sub && !/^latin(-ext)?$/.test(sub))) continue;
            const file = join(dir, `${slug}-${w}-${sub || 'all'}.woff2`);
            if (!N.fsExists(file)) { try { await call('download', [src, file, JSON.stringify({ 'User-Agent': UA })]); } catch { continue; } }
            faces.push({ file, weight: w, range });
          }
        }
        if (!faces.length) throw new Error('Could not download ' + family);
        N.fsWrite(manifest, JSON.stringify(faces));
        return { faces };
      } catch (err) { return { error: err.message || String(err) }; }
    },

    // Viral Shorts from YouTube / Twitch links (done on the phone, no downloads of whole videos)
    shortsPlatform: async (raw) => {
      const send = (stage, v) => emit('shorts', { stage: 'info', value: v == null ? null : v });
      let u; try { u = new URL(String(raw || '').trim()); } catch { return { error: 'That doesn’t look like a link.' }; }
      if (!/(^|\.)(youtube\.com|youtu\.be|twitch\.tv)$/i.test(u.hostname)) return { error: 'Only YouTube and Twitch links work here.' };
      try {
        const r = await call('linkInfo', [u.href], send);
        if (r.live) return { error: 'That stream is live right now. Try again after it ends (when the VOD is ready).' };
        const dur = +r.duration || 0;
        if (dur && dur < 20) return { error: 'That video is already short - Viral Shorts is for long videos, streams and podcasts.' };
        if (dur > 12 * 3600) return { error: 'That video is longer than 12 hours. Pick a shorter one.' };
        return { remote: true, url: u.href, id: String(r.id || '').replace(/[^\w-]/g, '').slice(0, 40), site: r.site, name: String(r.name || 'Video').replace(/[\\/:*?"<>|]+/g, ' ').slice(0, 90), duration: dur, words: r.words || null, heat: null, channel: r.channel || '' };
      } catch (e) { return { error: e.message || 'That link couldn’t be read.' }; }
    },
    shortsPlatformAudio: async (o) => {
      const dir = join(ROOT, 'shorts'); N.fsMkdir(dir);
      try { return { path: await call('linkSound', [o.url, dir], (stage, v) => emit('shorts', { stage: 'sound', value: v || 0 })) }; }
      catch (e) { return { error: /cancel/i.test(e.message) ? 'cancelled' : e.message }; }
    },
    shortsSection: async (o) => {
      const dir = join(ROOT, 'shorts'); N.fsMkdir(dir);
      try { const r = await call('linkCut', [o.url, Math.max(0, Math.floor(+o.start || 0)), Math.ceil(+o.end || 0), dir], (stage, v) => emit('shorts', { stage: 'section', value: v || 0 })); return { path: r.path, start: r.start }; }
      catch (e) { return { error: /cancel/i.test(e.message) ? 'cancelled' : e.message }; }
    },
    shortsCancelLink: async () => { N.linkCancel(); return true; },
    shortsLink: async (raw) => {
      // a direct link to a video or audio file
      let u; try { u = new URL(String(raw || '').trim()); } catch { return { error: 'That doesn’t look like a link.' }; }
      if (!/^https?:$/.test(u.protocol)) return { error: 'That doesn’t look like a link.' };
      const name = decodeURIComponent(u.pathname.split('/').pop() || 'download').replace(/[^\w .()-]+/g, '').slice(0, 80) || 'download.mp4';
      const dir = join(ROOT, 'shorts'); N.fsMkdir(dir);
      try { const p = await call('download', [u.href, join(dir, Date.now().toString(36) + '-' + name), ''], (s, v) => emit('shorts', { stage: 'download', value: v })); return { path: p, name }; }
      catch (e) { return { error: 'Couldn’t get that link: ' + e.message }; }
    },
    onShortsProgress: on('shorts'),

    // PC-only things: here they just do nothing
    onConvertProgress: on('convert'),
    onEnhProgress: on('enh'),
    onProxyProgress: on('proxy'),
    onUpdateProgress: on('update'),
    exportCancel: async () => true,
    proxySize: async () => 0,
    proxyClear: async () => true
  };
  window.flux = flux;
  window.__fluxAndroid = { call, N, fsUrl, join, ROOT, CACHE, b64, emit };
})();
