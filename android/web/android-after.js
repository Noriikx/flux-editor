/* Flux for Android — small changes to the editor after it has loaded (before it starts):
   phone-sized layout with sheets, touch on the timeline (pan, pinch to zoom, tap to move the playhead),
   the Android back button, saving when the app goes to the background, and export through the phone. */
(() => {
  'use strict';
  if (!window.FluxNative) return;
  const A = window.__fluxAndroid;
  document.documentElement.classList.add('android');
  document.body.classList.add('android');

  /* ---------- export: always MP4 made by the phone (no ffmpeg "fast mode" here) ---------- */
  if (typeof directPlan === 'function') directPlan = function () { return null; };
  if (typeof runExport === 'function') {
    const _run = runExport;
    runExport = function (opts) { return _run.call(this, Object.assign({}, opts, { format: 'mp4' })); };
  }
  // H.264 settings phones handle well (no B-frames, high profile when the phone supports it)
  if (typeof pickVideoCodec === 'function') {
    pickVideoCodec = async function (w, h, fps, bitrate) {
      if (typeof VideoEncoder === 'undefined') return null;
      const ios = !!window.__FLUX_IOS;
      // iPhone: a setting can be "supported" and still never give a frame back, so each one is tried for real
      const works = async (cfg) => {
        let got = 0, bad = false, enc = null;
        try {
          enc = new VideoEncoder({ output: () => { got++; }, error: () => { bad = true; } });
          enc.configure(cfg);
          const cv = new OffscreenCanvas(w, h), cx = cv.getContext('2d');
          for (let i = 0; i < 3; i++) {
            cx.fillStyle = i ? '#5b3cf5' : '#111'; cx.fillRect(0, 0, w, h);
            const f = new VideoFrame(cv, { timestamp: Math.round(i * 1e6 / fps) }); enc.encode(f, { keyFrame: i === 0 }); f.close();
          }
          await Promise.race([enc.flush().catch(() => {}), new Promise((r) => setTimeout(r, 3500))]);
        } catch { bad = true; }
        try { enc && enc.state !== 'closed' && enc.close(); } catch {}
        return got > 0 && !bad;
      };
      const codecs = ['avc1.640033', 'avc1.640028', 'avc1.4D4033', 'avc1.4D0028', 'avc1.42E033', 'avc1.42E028'];
      const modes = ios
        ? [['no-preference', 'quality'], ['prefer-hardware', 'quality'], ['no-preference', 'realtime'], ['prefer-hardware', 'realtime'], ['prefer-software', 'quality']]
        : [['prefer-hardware', 'realtime'], ['no-preference', 'realtime']];
      let tries = 0;
      for (const [hw, lat] of modes) {
        for (const codec of codecs) {
          const cfg = { codec, width: w, height: h, bitrate, framerate: fps, hardwareAcceleration: hw, latencyMode: lat, bitrateMode: 'variable', avc: { format: 'annexb' } };
          let ok = null;
          try { const s = await VideoEncoder.isConfigSupported(cfg); if (s.supported) ok = s.config || cfg; } catch {}
          if (!ok) continue;
          if (!ios) return ok;
          if (await works(ok)) { window.__fluxEncoder = ok; return ok; }
          if (++tries >= 8) return null;
          break; // this mode hangs: try the next mode rather than every profile
        }
      }
      return null;
    };
  }
  // the finished window: Share / Open instead of "Show in folder"
  const _done = window.exportDone;
  if (typeof _done === 'function') {
    window.exportDone = function (res) {
      if (!res || !res.ok || !res.android) return _done.apply(this, arguments);
      const box = modal(`<div class="success-icon">${ICON.check}</div><h2>Your video is ready</h2><p class="sub">${window.__FLUX_IOS ? 'Saved in your <b>Photos</b>' : 'Saved in your gallery: <b>Movies › Flux</b>'}</p>
        <div class="footer"><button class="btn ghost" data-a="close">Close</button><button class="btn ghost" data-a="open">Watch</button><button class="btn primary" data-a="share">Share</button></div>`);
      $('[data-a=close]', box).onclick = closeModal;
      $('[data-a=open]', box).onclick = () => { A.N.view(String(res.path), 'video/mp4'); };
      $('[data-a=share]', box).onclick = () => { A.N.share(String(res.path), 'video/mp4'); };
    };
  }
  // keep the screen on while exporting
  if (typeof renderFrames === 'function') {
    const _rf = renderFrames;
    renderFrames = async function () { A.N.keepAwake(true); try { return await _rf.apply(this, arguments); } finally { A.N.keepAwake(false); } };
  }

  /* ---------- export: exact frames, decoded in order with the phone's video decoder ----------
     Same idea as the PC app (ffmpeg there): no seeking for every frame. If a video can't be read this way,
     the normal player takes over for that clip. */
  if (typeof VideoDecoder !== 'undefined' && typeof xfOpen === 'function' && A.N.demuxOpen) {
    api.xfOpen = async () => ({}); // tells the export to use exact frames
    api.xfClose = async () => true;
    const fromB64 = (s) => { const bin = atob(s), u = new Uint8Array(bin.length); for (let i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i); return u; };
    xfOpen = async function (job, c, w, t) {
      const m = getMedia(c.mediaId);
      const sp = c.speed || 1;
      let srcStart = c.in + (t - c.start) * sp, tS = t;
      if (srcStart < 0) { tS = c.start - c.in / sp; srcStart = 0; }
      const [dw, dh] = xfNeed(c, job.w, job.h);
      let info = null;
      try { info = JSON.parse(A.N.demuxOpen(String(m.path), srcStart) || 'null'); } catch {}
      if (!info) return { failed: true };
      let cfg = null;
      for (const codec of info.codecs || []) {
        for (const hw of ['prefer-hardware', 'no-preference']) {
          const tryCfg = { codec, codedWidth: info.width, codedHeight: info.height, hardwareAcceleration: hw };
          try { const r = await VideoDecoder.isConfigSupported(tryCfg); if (r.supported) { cfg = r.config || tryCfg; break; } } catch {}
        }
        if (cfg) break;
      }
      if (!cfg) { A.N.demuxClose(info.id); return { failed: true }; }
      const cv = document.createElement('canvas'); cv.width = dw; cv.height = dh;
      const st = { id: info.id, tS, srcStart, sp, fps: job.fps, w: dw, h: dh, rot: info.rotation || 0, canvas: cv, g: cv.getContext('2d'), has: false, failed: false, closed: false,
        frames: [], eof: false, flushed: false, wake: null };
      try {
        st.dec = new VideoDecoder({
          output: (f) => { if (st.closed) { f.close(); return; } st.frames.push(f); const w2 = st.wake; st.wake = null; if (w2) w2(); },
          error: (e) => { console.warn('decoder', e); st.failed = true; const w2 = st.wake; st.wake = null; if (w2) w2(); }
        });
        st.dec.configure(cfg);
      } catch (e) { A.N.demuxClose(info.id); return { failed: true }; }
      return st;
    };
    async function feed(st) {
      if (st.eof) {
        if (!st.flushed) { st.flushed = true; try { await st.dec.flush(); } catch {} }
        return false;
      }
      let list = [];
      try { list = JSON.parse(A.N.demuxRead(st.id, 1 << 20) || '[]'); } catch {}
      if (!list.length) { st.eof = true; return feed(st); }
      for (const s of list) {
        if (!st.started && !s.k) continue; // start at a keyframe
        st.started = true;
        try { st.dec.decode(new EncodedVideoChunk({ type: s.k ? 'key' : 'delta', timestamp: s.t, data: fromB64(s.d) })); } catch (e) { st.failed = true; return false; }
      }
      return true;
    }
    xfFrame = async function (st, k) {
      if (st.failed || st.closed) return;
      const target = Math.round((st.srcStart + (k / st.fps) * st.sp) * 1e6) + 500;
      for (let guard = 0; guard < 4000; guard++) {
        // keep only the newest frame that isn't later than this moment
        while (st.frames.length >= 2 && st.frames[1].timestamp <= target) st.frames.shift().close();
        const last = st.frames[st.frames.length - 1];
        if (last && (last.timestamp > target || (st.flushed && st.dec.decodeQueueSize === 0))) break;
        if (st.failed) return;
        // the decoder holds only a few frames: give it more only when it needs them
        if (st.dec.decodeQueueSize < 4) { const more = await feed(st); if (!more && st.flushed && !st.frames.length) break; }
        if (st.dec.decodeQueueSize > 0 || (!st.flushed && st.eof)) await new Promise((r) => { st.wake = r; setTimeout(r, 30); });
      }
      const f = st.frames[0];
      if (!f) return;
      const g = st.g, W = st.w, H = st.h;
      g.save();
      if (st.rot === 90 || st.rot === 270) {
        g.translate(W / 2, H / 2); g.rotate((st.rot * Math.PI) / 180); g.drawImage(f, -H / 2, -W / 2, H, W);
      } else if (st.rot === 180) {
        g.translate(W / 2, H / 2); g.rotate(Math.PI); g.drawImage(f, -W / 2, -H / 2, W, H);
      } else g.drawImage(f, 0, 0, W, H);
      g.restore();
      st.has = true;
    };
    xfStop = function (st) {
      if (!st || st.closed) return;
      st.closed = true;
      for (const f of st.frames || []) { try { f.close(); } catch {} }
      st.frames = [];
      try { st.dec && st.dec.state !== 'closed' && st.dec.close(); } catch {}
      if (st.id) A.N.demuxClose(st.id);
    };
  }

  /* ---------- back button & going to the background ---------- */
  window.fluxBack = () => {
    const ctx = document.querySelector('.ctx-menu');
    if (ctx) { if (typeof closeContextMenu === 'function') closeContextMenu(); else ctx.remove(); return true; }
    if (document.body.classList.contains('fx-sheet-open')) { closeSheets(); return true; }
    const bd = document.querySelector('#modalRoot .backdrop, .backdrop.show, .modal-backdrop');
    if (bd && typeof closeModal === 'function' && !state.exporting) { closeModal(); return true; }
    if (state.inEditor && typeof goHome === 'function') { goHome(); return true; }
    return false;
  };
  window.fluxSaveNow = () => { try { if (state.inEditor && typeof saveNow === 'function') saveNow({ sync: true }); } catch {} };
  document.addEventListener('visibilitychange', () => { if (document.hidden) window.fluxSaveNow(); });

  /* ---------- phone & small-tablet layout: library and inspector open as sheets ---------- */
  const compact = matchMedia('(max-width: 999px), (max-height: 560px)');
  const nav = document.createElement('nav');
  nav.id = 'fxNav';
  nav.innerHTML = `
    <button data-sheet="library"><svg viewBox="0 0 24 24"><rect x="3" y="5" width="18" height="14" rx="2"/><path d="m10 9 5 3-5 3z"/></svg><span>Media</span></button>
    <button data-act="text"><svg viewBox="0 0 24 24"><path d="M5 6V4h14v2"/><path d="M12 4v16"/><path d="M9 20h6"/></svg><span>Text</span></button>
    <button data-act="split"><svg viewBox="0 0 24 24"><circle cx="6" cy="6" r="3"/><circle cx="6" cy="18" r="3"/><path d="M20 4 8.1 15.9M14.5 14.5 20 20M8.1 8.1 12 12"/></svg><span>Split</span></button>
    <button data-sheet="inspector"><svg viewBox="0 0 24 24"><path d="M4 21v-7M4 10V3M12 21v-9M12 8V3M20 21v-5M20 12V3M1 14h6M9 8h6M17 16h6"/></svg><span>Edit</span></button>
    <button data-act="more"><svg viewBox="0 0 24 24"><circle cx="5" cy="12" r="1.6"/><circle cx="12" cy="12" r="1.6"/><circle cx="19" cy="12" r="1.6"/></svg><span>More</span></button>`;
  document.body.appendChild(nav);
  const scrim = document.createElement('div');
  scrim.id = 'fxScrim';
  document.body.appendChild(scrim);
  function closeSheets() {
    document.body.classList.remove('fx-sheet-open', 'fx-sheet-library', 'fx-sheet-inspector');
    for (const b of nav.querySelectorAll('[data-sheet]')) b.classList.remove('on');
  }
  function openSheet(which) {
    const was = document.body.classList.contains('fx-sheet-' + which);
    closeSheets();
    if (was) return;
    document.body.classList.add('fx-sheet-open', 'fx-sheet-' + which);
    const b = nav.querySelector(`[data-sheet="${which}"]`); if (b) b.classList.add('on');
    if (which === 'inspector' && typeof renderInspector === 'function') renderInspector();
    window.dispatchEvent(new Event('resize'));
  }
  window.fluxOpenSheet = openSheet;
  scrim.addEventListener('click', closeSheets);
  nav.addEventListener('click', (e) => {
    const b = e.target.closest('button'); if (!b) return;
    if (b.dataset.sheet) return openSheet(b.dataset.sheet);
    closeSheets();
    const a = b.dataset.act;
    const click = (id) => { const x = document.getElementById(id); if (x) x.click(); };
    if (a === 'text') click('btnAddText');
    else if (a === 'split') click('btnSplit');
    else if (a === 'more') moreMenu(b);
  });
  function moreMenu(b) {
    const r = b.getBoundingClientRect();
    const items = [];
    const add = (label, sel) => { const x = document.querySelector(sel); if (x) items.push({ label, fn: () => x.click() }); };
    add('Delete', '#btnDelete'); add('Duplicate', '#btnDuplicate'); add('Marker', '#btnMarker'); add('Record voiceover', '#btnRecTl');
    add('Translate subtitles', '#btnSubs'); add('Audio mixer', '#btnMixer'); add('AI Editor', '#btnAI'); add('Time machine', '#btnTimeMachine');
    add('Edit together (Share)', '.co-share'); add('Premium', '#btnPremium'); add('Settings', '#btnSettings'); add('Help', '#btnHelp');
    if (typeof contextMenu === 'function') {
      contextMenu(r.left, r.top, items);
      // open upwards from the bar
      const m = document.querySelector('.ctx-menu');
      if (m) { const h = m.getBoundingClientRect().height; m.style.top = Math.max(6, r.top - h - 6) + 'px'; m.style.left = Math.max(6, Math.min(innerWidth - m.offsetWidth - 6, r.left + r.width / 2 - m.offsetWidth / 2)) + 'px'; }
    }
  }
  // a little bar on top of each sheet to close it
  for (const id of ['library', 'inspector']) {
    const p = document.getElementById(id); if (!p) continue;
    const g = document.createElement('div');
    g.className = 'fx-grab';
    g.innerHTML = '<i></i><button aria-label="Close"><svg viewBox="0 0 24 24"><path d="M18 6 6 18M6 6l12 12"/></svg></button>';
    g.querySelector('button').onclick = closeSheets;
    p.prepend(g);
    // swipe the sheet down to close it
    let y0 = null;
    g.addEventListener('pointerdown', (e) => { y0 = e.clientY; g.setPointerCapture(e.pointerId); });
    g.addEventListener('pointermove', (e) => { if (y0 != null) p.style.transform = `translateY(${Math.max(0, e.clientY - y0)}px)`; });
    const end = (e) => { if (y0 == null) return; const d = e.clientY - y0; y0 = null; p.style.transform = ''; if (d > 80) closeSheets(); };
    g.addEventListener('pointerup', end); g.addEventListener('pointercancel', end);
  }
  // picking something to add from the library closes the sheet so you see it land
  document.addEventListener('dblclick', (e) => { if (compact.matches && e.target.closest('#library .media-item')) setTimeout(closeSheets, 150); }, true);
  // the panel layout script sets fixed column widths; compact mode overrides them in CSS
  const sync = () => { document.body.classList.toggle('fx-compact', compact.matches); if (!compact.matches) closeSheets(); };
  compact.addEventListener('change', () => { sync(); window.dispatchEvent(new Event('resize')); });
  sync();

  /* ---------- touch on the timeline ---------- */
  const lanes = document.getElementById('tlLanes'), scroller = document.getElementById('tlScroll');
  if (lanes && scroller) {
    const touches = new Map();
    let mode = null, start = null;
    const isEmpty = (t) => !t.closest('.clip, .junction, .trans-band, .fade-h, .vol-line, .bl-h, .bleep-pin');
    lanes.addEventListener('pointerdown', (e) => {
      if (e.pointerType !== 'touch') return;
      touches.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (touches.size === 2) {
        // two fingers: pinch to zoom, drag to move around
        const [a, b] = [...touches.values()];
        mode = 'pinch';
        start = { d: Math.hypot(a.x - b.x, a.y - b.y) || 1, z: state.zoom, cx: (a.x + b.x) / 2, cy: (a.y + b.y) / 2, sl: scroller.scrollLeft, st: scroller.scrollTop,
          t: typeof timeAtClientX === 'function' ? timeAtClientX((a.x + b.x) / 2) : 0 };
        e.stopImmediatePropagation(); e.preventDefault();
        return;
      }
      if (touches.size === 1 && isEmpty(e.target)) {
        // one finger on empty space: slide the timeline (a tap moves the playhead)
        mode = 'pan';
        start = { x: e.clientX, y: e.clientY, sl: scroller.scrollLeft, st: scroller.scrollTop, moved: false, time: performance.now() };
        try { lanes.setPointerCapture(e.pointerId); } catch {}
        e.stopImmediatePropagation(); e.preventDefault();
      }
    }, true);
    lanes.addEventListener('pointermove', (e) => {
      if (e.pointerType !== 'touch' || !touches.has(e.pointerId)) return;
      touches.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (mode === 'pinch' && touches.size >= 2) {
        const [a, b] = [...touches.values()];
        const d = Math.hypot(a.x - b.x, a.y - b.y) || 1;
        if (typeof setZoom === 'function') setZoom(start.z * (d / start.d), start.t);
        scroller.scrollTop = start.st - ((a.y + b.y) / 2 - start.cy);
        e.stopImmediatePropagation();
      } else if (mode === 'pan') {
        const dx = e.clientX - start.x, dy = e.clientY - start.y;
        if (Math.abs(dx) + Math.abs(dy) > 6) start.moved = true;
        scroller.scrollLeft = start.sl - dx; scroller.scrollTop = start.st - dy;
        e.stopImmediatePropagation();
      }
    }, true);
    const up = (e) => {
      if (e.pointerType !== 'touch') return;
      const was = touches.get(e.pointerId);
      touches.delete(e.pointerId);
      if (mode === 'pan' && !start.moved && was && performance.now() - start.time < 500) {
        // a tap: move the playhead there and clear the selection
        if (typeof select === 'function') select(null);
        if (typeof seek === 'function' && typeof timeAtClientX === 'function') seek(Math.max(0, timeAtClientX(was.x)));
      }
      if (!touches.size) mode = null;
      else if (mode === 'pinch') mode = 'done';
      e.stopImmediatePropagation();
    };
    lanes.addEventListener('pointerup', up, true);
    lanes.addEventListener('pointercancel', up, true);
  }

  /* ---------- the keyboard on a phone: Enter closes it in single-line boxes ---------- */
  document.addEventListener('keydown', (e) => { if (e.key === 'Enter' && e.target.matches && e.target.matches('input[type=text], input:not([type])')) e.target.blur(); }, true);

  /* ---------- things that only exist on the PC ---------- */
  const hide = ['.win-ctrls'];
  for (const s of hide) for (const x of document.querySelectorAll(s)) x.remove();
})();
