/* Flux for iPhone — self-test. Only runs when the app is started with -FluxSelfTest (GitHub's iPhone simulator).
   The same checks as the Android emulator test: open a video and a song, waveform, timeline pictures,
   sound at 2x, copyright check, export an MP4 and save it to Photos, project saved. Results go to
   <data>/test-out/results.json; the workflow then checks the MP4 itself with ffprobe. */
(async () => {
  const N = window.FluxNative;
  const dir = N.dataDir(), out = dir + '/test-out';
  N.fsMkdir(out);
  const results = [], log = [];
  const save = () => N.fsWrite(out + '/results.json', JSON.stringify({ results, log, errors: (window.__testErrors || []).slice(0, 30) }, null, 1));
  const note = (s) => { log.push(new Date().toISOString().slice(11, 19) + ' ' + s); save(); };
  const check = (name, ok, info) => { results.push({ name, ok: !!ok, info }); note((ok ? 'PASS ' : 'FAIL ') + name + ' - ' + JSON.stringify(info)); };
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  try {
    note('started');
    for (let i = 0; i < 30 && typeof createProject !== 'function'; i++) await sleep(500);
    const info = { platform: window.flux && window.flux.platform, secure: window.isSecureContext, ua: navigator.userAgent, enc: typeof VideoEncoder, dec: typeof VideoDecoder,
      compact: document.body.classList.contains('fx-compact'), w: innerWidth, h: innerHeight, origin: location.origin };
    check('bridge ready', info.platform === 'ios' && info.enc === 'function', info);
    try { closeModal(); } catch {}
    await createProject('iPhone test', '16:9');
    await importFiles([{ path: dir + '/test/clip.mp4', name: 'clip.mp4', size: 1 }, { path: dir + '/test/song.mp3', name: 'song.mp3', size: 1 }]);
    await sleep(5000);
    const media = P.media.map((m) => ({ name: m.name, kind: m.kind, duration: m.duration, w: m.width, h: m.height, missing: !!m.missing, error: m.error || '' }));
    check('video opened', media.some((m) => m.kind === 'video' && Math.abs(m.duration - 6) < 0.3 && m.w === 1280), media);
    check('song opened', media.some((m) => m.kind === 'audio' && Math.abs(m.duration - 8) < 0.4), media);
    commit(() => {
      const v = P.media.find((m) => m.kind === 'video'), a = P.media.find((m) => m.kind === 'audio');
      P.clips.push(makeMediaClip(v, P.tracks.find((t) => t.type === 'video').id, 0));
      const ac = makeMediaClip(a, P.tracks.filter((t) => t.type === 'audio').pop().id, 0); ac.speed = 2; P.clips.push(ac);
    });
    fitZoom(); seek(2);
    await sleep(6000);
    N.fsWrite(out + '/stage', 'editor');
    await sleep(3000);

    const f = dir + '/test/clip.mp4', s = dir + '/test/song.mp3';
    const h = {};
    try { const r = await api.mediaPeaks(s); h.peaks = r && r.peaks ? r.peaks.length : -1; } catch (e) { h.peaks = 'err ' + e.message; }
    try { const r = await api.mediaStrip({ file: f, duration: 6, count: 12 }); h.strip = r && r.file ? [r.n, r.cols, r.rows] : null; } catch (e) { h.strip = 'err ' + e.message; }
    try { const b = await api.audioExtract({ file: s, start: 1, dur: 4, speed: 2 }); h.extract2x = b ? b.byteLength / 8 / 48000 : null; } catch (e) { h.extract2x = 'err ' + e.message; }
    try { const b = await api.audioExtract({ file: f, start: 0.5, dur: 2, speed: 1 }); h.extract1x = b ? b.byteLength / 8 / 48000 : null; } catch (e) { h.extract1x = 'err ' + e.message; }
    try { h.copyright = await api.copyrightCheck(s); } catch (e) { h.copyright = 'err ' + e.message; }
    try { h.tts = await api.ttsStatus(); } catch (e) { h.tts = 'err ' + e.message; }
    check('waveform (peaks)', h.peaks > 300 && h.peaks < 340, h.peaks);
    check('timeline pictures', Array.isArray(h.strip), h.strip);
    check('sound at 2x keeps length right', Math.abs(h.extract2x - 2) < 0.08, h.extract2x);
    check('sound at 1x', Math.abs(h.extract1x - 2) < 0.05, h.extract1x);
    check('copyright check', h.copyright && h.copyright.v === 'likely', h.copyright);
    note('tts status ' + JSON.stringify(h.tts));
    try {
      const v = await api.ttsSpeak({ text: 'Hello from Flux on iPhone.', voice: 'ava', rate: 1 });
      note('tts speak ' + JSON.stringify(v).slice(0, 300));
    } catch (e) { note('tts speak err ' + e.message); }

    // what the phone's video encoder and decoder can do (to find out why an export might hang)
    const within = (p, ms, what) => Promise.race([p, new Promise((_, no) => setTimeout(() => no(new Error(what + ' timed out')), ms))]);
    try {
      const cfg = await pickVideoCodec(1280, 720, 30, 8e6);
      note('encoder config (tried for real) ' + JSON.stringify(cfg));
      if (cfg) {
        const chunks = [];
        let encErr = null;
        const enc = new VideoEncoder({ output: (c) => { const b = new Uint8Array(c.byteLength); c.copyTo(b); chunks.push([c.type, b.length, Array.from(b.slice(0, 6))]); }, error: (e) => { encErr = String(e); } });
        enc.configure(cfg);
        const cv = new OffscreenCanvas(1280, 720), cx = cv.getContext('2d');
        for (let i = 0; i < 6; i++) {
          cx.fillStyle = `hsl(${i * 40},70%,50%)`; cx.fillRect(0, 0, 1280, 720);
          const f = new VideoFrame(cv, { timestamp: i * 33333 }); enc.encode(f, { keyFrame: i === 0 }); f.close();
        }
        try { await within(enc.flush(), 15000, 'encoder flush'); } catch (e) { encErr = encErr || e.message; }
        note('encoder: ' + chunks.length + ' chunks ' + JSON.stringify(chunks.slice(0, 3)) + ' err ' + encErr + ' state ' + enc.state);
        try { enc.close(); } catch {}
      }
    } catch (e) { note('encoder test crashed ' + e.message); }
    try {
      const info = JSON.parse(N.demuxOpen(dir + '/test/clip.mp4', 0));
      note('demux ' + JSON.stringify(info));
      const samples = JSON.parse(N.demuxRead(info.id, 400000));
      N.demuxClose(info.id);
      note('demux samples ' + samples.length + ' first ' + JSON.stringify(samples.slice(0, 2).map((x) => [x.t, x.k, x.d.length])));
      let dcfg = null;
      for (const codec of info.codecs) { const c = { codec, codedWidth: info.width, codedHeight: info.height }; try { const r = await VideoDecoder.isConfigSupported(c); if (r.supported) { dcfg = c; break; } } catch {} }
      note('decoder config ' + JSON.stringify(dcfg));
      if (dcfg) {
        let outs = 0, decErr = null;
        const dec = new VideoDecoder({ output: (f) => { outs++; f.close(); }, error: (e) => { decErr = String(e); } });
        dec.configure(dcfg);
        for (const x of samples.slice(0, 20)) {
          const bin = Uint8Array.from(atob(x.d), (ch) => ch.charCodeAt(0));
          dec.decode(new EncodedVideoChunk({ type: x.k ? 'key' : 'delta', timestamp: x.t, data: bin }));
        }
        try { await within(dec.flush(), 15000, 'decoder flush'); } catch (e) { decErr = decErr || e.message; }
        note('decoder: ' + outs + ' frames out of ' + Math.min(20, samples.length) + ' err ' + decErr + ' state ' + dec.state);
        try { dec.close(); } catch {}
      }
    } catch (e) { note('decoder test crashed ' + e.message); }

    // export (the main thing)
    window.__res = null;
    const d = window.exportDone;
    window.exportDone = (r) => { window.__res = r; return d(r); };
    runExport({ res: 720, fps: 30, quality: 'standard', format: 'mp4' }).catch((e) => { window.__res = { ok: false, error: 'threw ' + (e && e.message) }; });
    const t0 = Date.now();
    for (let i = 0; i < 150 && !window.__res; i++) {
      await sleep(1000);
      if (i % 10 === 0) note('export ' + JSON.stringify([(document.querySelector('#exLabel') || {}).textContent, (document.querySelector('#exSub') || {}).textContent]));
    }
    const res = window.__res;
    check('export finished', res && res.ok, res);
    note('export took ' + ((Date.now() - t0) / 1000).toFixed(1) + ' s');
    if (res && res.ok) N.fsWrite(out + '/export-path.txt', String(res.file || res.path));
    N.fsWrite(out + '/stage', 'exported');
    await sleep(2500);
    try { closeModal(); } catch {}

    saveNow({ sync: true });
    const saved = (await api.projectsList()).map((p) => [p.name, p.clips]);
    check('project saved', saved.some((p) => p[0] === 'iPhone test' && p[1] === 2), saved);
    goHome();
    await sleep(1500);
    N.fsWrite(out + '/stage', 'home');
    await sleep(2500);
    const errs = (window.__testErrors || []).filter((e) => !/AudioContext|favicon|Failed to load resource|ResizeObserver/.test(e));
    check('no errors in the page', !errs.length, errs.slice(0, 10));
  } catch (e) {
    check('test crashed', false, String((e && (e.stack || e.message)) || e));
  }
  save();
  N.fsWrite(out + '/done', '1');
})()
