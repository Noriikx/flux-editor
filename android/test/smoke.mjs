// Runs Flux for Android in the Android emulator on GitHub and checks the parts that only work on a real Android:
// opening a video, the timeline pictures and waveform, sound at 2x speed, export to MP4, saving to the gallery.
// Needs: adb on PATH, the debug app installed and started, ffmpeg/ffprobe, and playwright-core.
import { chromium } from 'playwright-core';
import { execFileSync, execSync } from 'node:child_process';
import fs from 'node:fs';

const OUT = process.env.OUT || 'test-out';
fs.mkdirSync(OUT, { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const adb = (...a) => execFileSync('adb', a, { encoding: 'utf8', maxBuffer: 1 << 26 });
const results = [];
const check = (name, ok, info) => { results.push({ name, ok: !!ok, info }); console.log((ok ? 'PASS ' : 'FAIL ') + name + (info ? ' - ' + (typeof info === 'string' ? info : JSON.stringify(info)) : '')); };

// test media
execSync(`ffmpeg -v error -y -f lavfi -i testsrc2=size=1280x720:rate=30:d=6 -f lavfi -i sine=f=330:d=6 -c:v libx264 -profile:v high -pix_fmt yuv420p -c:a aac -shortest ${OUT}/clip.mp4`);
execSync(`ffmpeg -v error -y -f lavfi -i "sine=f=220:d=8" -metadata artist="Some Band" -metadata album="Nights" -metadata track=3 -c:a libmp3lame ${OUT}/song.mp3`);
adb('push', `${OUT}/clip.mp4`, '/data/local/tmp/clip.mp4');
adb('push', `${OUT}/song.mp3`, '/data/local/tmp/song.mp3');
adb('shell', 'run-as app.flux.editor sh -c "mkdir -p files/test && cp /data/local/tmp/clip.mp4 files/test/clip.mp4 && cp /data/local/tmp/song.mp3 files/test/song.mp3"');

// connect to the app's page
let sock = '';
for (let i = 0; i < 30 && !sock; i++) {
  const m = /@(webview_devtools_remote_\d+)/.exec(adb('shell', 'cat', '/proc/net/unix'));
  if (m) sock = m[1]; else await sleep(1000);
}
if (!sock) { console.log('no WebView debug socket'); process.exit(1); }
adb('forward', 'tcp:9333', 'localabstract:' + sock);
const browser = await chromium.connectOverCDP('http://127.0.0.1:9333');
let page = null;
for (let i = 0; i < 30 && !page; i++) { for (const c of browser.contexts()) for (const p of c.pages()) if (p.url().includes('appassets')) page = p; if (!page) await sleep(1000); }
check('editor page found', page, page && page.url());
const errors = [];
page.on('pageerror', (e) => errors.push(e.message));
page.on('console', (m) => { if (m.type() === 'error') errors.push(m.text().slice(0, 300)); });
await sleep(3000);
await page.screenshot({ path: `${OUT}/1-home.png` });

const info = await page.evaluate(() => ({ platform: window.flux && window.flux.platform, version: window.__FLUX_ANDROID && window.__FLUX_ANDROID.version, ua: navigator.userAgent, enc: typeof VideoEncoder, dec: typeof VideoDecoder, compact: document.body.classList.contains('fx-compact') }));
check('bridge ready', info.platform === 'android', info);

// close any welcome windows, then make a project with the test video and song
await page.evaluate(() => { try { closeModal(); } catch {} });
const dir = await page.evaluate(() => window.FluxNative.dataDir());
await page.evaluate(async (dir) => {
  await createProject('Emulator test', '16:9');
  await importFiles([{ path: dir + '/test/clip.mp4', name: 'clip.mp4', size: 1 }, { path: dir + '/test/song.mp3', name: 'song.mp3', size: 1 }]);
}, dir);
await sleep(5000);
const media = await page.evaluate(() => P.media.map((m) => ({ name: m.name, kind: m.kind, duration: m.duration, w: m.width, h: m.height, missing: !!m.missing, error: m.error || '' })));
check('video opened', media.some((m) => m.kind === 'video' && Math.abs(m.duration - 6) < 0.3 && m.w === 1280), media);
check('song opened', media.some((m) => m.kind === 'audio' && Math.abs(m.duration - 8) < 0.4), media);
await page.evaluate(() => {
  commit(() => {
    const v = P.media.find((m) => m.kind === 'video'), a = P.media.find((m) => m.kind === 'audio');
    P.clips.push(makeMediaClip(v, P.tracks.find((t) => t.type === 'video').id, 0));
    const ac = makeMediaClip(a, P.tracks.filter((t) => t.type === 'audio').pop().id, 0); ac.speed = 2; P.clips.push(ac);
  });
  fitZoom(); seek(2);
});
await sleep(6000);
await page.screenshot({ path: `${OUT}/2-editor.png` });

// the phone's own helpers
const helpers = await page.evaluate(async (dir) => {
  const out = {};
  const f = dir + '/test/clip.mp4', s = dir + '/test/song.mp3';
  try { const r = await api.mediaPeaks(s); out.peaks = r && r.peaks ? r.peaks.length : -1; } catch (e) { out.peaks = 'err ' + e.message; }
  try { const r = await api.mediaStrip({ file: f, duration: 6, count: 12 }); out.strip = r && r.file ? [r.n, r.cols, r.rows] : null; } catch (e) { out.strip = 'err ' + e.message; }
  try { const b = await api.audioExtract({ file: s, start: 1, dur: 4, speed: 2 }); out.extract2x = b ? b.byteLength / 8 / 48000 : null; } catch (e) { out.extract2x = 'err ' + e.message; }
  try { const b = await api.audioExtract({ file: f, start: 0.5, dur: 2, speed: 1 }); out.extract1x = b ? b.byteLength / 8 / 48000 : null; } catch (e) { out.extract1x = 'err ' + e.message; }
  try { out.copyright = await api.copyrightCheck(s); } catch (e) { out.copyright = 'err ' + e.message; }
  try { out.tts = await api.ttsStatus(); } catch (e) { out.tts = 'err ' + e.message; }
  try { out.fileExists = await api.fileExists(f); } catch (e) { out.fileExists = 'err'; }
  return out;
}, dir);
check('waveform (peaks)', helpers.peaks > 300 && helpers.peaks < 340, helpers.peaks);
check('timeline pictures', Array.isArray(helpers.strip), helpers.strip);
check('sound at 2x keeps length right', Math.abs(helpers.extract2x - 2) < 0.08, helpers.extract2x);
check('sound at 1x', Math.abs(helpers.extract1x - 2) < 0.05, helpers.extract1x);
check('copyright check', helpers.copyright && helpers.copyright.v === 'likely', helpers.copyright);
console.log('tts status', JSON.stringify(helpers.tts));

// export (the main thing)
await page.evaluate(() => { window.__res = null; const d = window.exportDone; window.exportDone = (r) => { window.__res = r; return d(r); }; runExport({ res: 720, fps: 30, quality: 'standard', format: 'mp4' }).catch((e) => { window.__res = { ok: false, error: 'threw ' + e.message }; }); });
let res = null;
const t0 = Date.now();
for (let i = 0; i < 300 && !res; i++) {
  await sleep(1000);
  res = await page.evaluate(() => window.__res);
  if (i % 10 === 0) console.log('export', await page.evaluate(() => [(document.querySelector('#exLabel') || {}).textContent, (document.querySelector('#exSub') || {}).textContent]));
}
check('export finished', res && res.ok, res);
console.log('export took', ((Date.now() - t0) / 1000).toFixed(1), 's');
await page.screenshot({ path: `${OUT}/3-exported.png` });
if (res && res.ok) {
  const file = res.file || '';
  try {
    execSync(`adb exec-out run-as app.flux.editor cat "${file.replace(/^\/data\/user\/0\/app\.flux\.editor\//, '').replace(/^\/data\/data\/app\.flux\.editor\//, '')}" > ${OUT}/export.mp4`);
    const probe = execFileSync('ffprobe', ['-v', 'error', '-show_entries', 'stream=codec_name,width,height,nb_frames,sample_rate,channels', '-show_entries', 'format=duration', '-of', 'json', `${OUT}/export.mp4`], { encoding: 'utf8' });
    const j = JSON.parse(probe);
    const v = j.streams.find((s) => s.codec_name === 'h264'), a = j.streams.find((s) => s.codec_name === 'aac');
    check('MP4 has picture', v && v.width === 1280 && v.height === 720 && Math.abs(+v.nb_frames - 180) <= 2, v);
    check('MP4 has sound', a && +a.sample_rate === 48000 && +a.channels === 2, a);
    check('MP4 length', Math.abs(+j.format.duration - 6) < 0.15, j.format.duration);
    execSync(`ffmpeg -v error -y -ss 3 -i ${OUT}/export.mp4 -frames:v 1 ${OUT}/export-frame-3s.png`);
    execSync(`ffmpeg -v error -y -ss 3 -i ${OUT}/clip.mp4 -frames:v 1 ${OUT}/source-frame-3s.png`);
    // the same frame as the source? (compare a small grayscale version)
    const g = (f) => execFileSync('ffmpeg', ['-v', 'error', '-i', f, '-vf', 'scale=32:18,format=gray', '-f', 'rawvideo', '-'], { maxBuffer: 1 << 20 });
    const A = g(`${OUT}/export-frame-3s.png`), B = g(`${OUT}/source-frame-3s.png`);
    let diff = 0; for (let i = 0; i < A.length; i++) diff += Math.abs(A[i] - B[i]);
    check('exported frame matches the source', diff / A.length < 12, (diff / A.length).toFixed(2));
    const gal = adb('shell', 'content', 'query', '--uri', 'content://media/external/video/media', '--projection', '_display_name:relative_path');
    check('saved in the gallery (Movies/Flux)', /Emulator test\.mp4/.test(gal) && /Movies\/Flux/.test(gal), gal.split('\n').filter((l) => /Flux/.test(l)).join(' | '));
  } catch (e) { check('reading the export', false, e.message); }
}

// projects are saved as files
const saved = await page.evaluate(async () => { saveNow({ sync: true }); return (await api.projectsList()).map((p) => [p.name, p.clips]); });
check('project saved', saved.some((p) => p[0] === 'Emulator test' && p[1] === 2), saved);
await page.evaluate(() => goHome());
await sleep(1500);
await page.screenshot({ path: `${OUT}/4-home.png` });
check('no errors in the page', !errors.filter((e) => !/AudioContext|favicon|net::ERR|Failed to load resource/.test(e)).length, errors.slice(0, 10));
fs.writeFileSync(`${OUT}/results.json`, JSON.stringify(results, null, 2));
await browser.close().catch(() => {});
const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} passed`);
process.exit(failed.length ? 1 : 0);
