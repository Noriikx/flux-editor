// Reads the self-test's results and checks the exported MP4 itself (picture, sound, length, same frame as the source).
import fs from 'node:fs';
import { execFileSync } from 'node:child_process';

const OUT = process.argv[2] || 'ios/test/out';
let data = { results: [], log: [], errors: [] };
try { data = JSON.parse(fs.readFileSync(`${OUT}/results.json`, 'utf8')); } catch { console.log('no results.json - the self-test never wrote anything'); }
const results = data.results || [];
for (const l of data.log || []) console.log(l);
if ((data.errors || []).length) console.log('page errors:', JSON.stringify(data.errors, null, 1));
const check = (name, ok, info) => { results.push({ name, ok: !!ok, info }); console.log((ok ? 'PASS ' : 'FAIL ') + name + (info ? ' - ' + (typeof info === 'string' ? info : JSON.stringify(info)) : '')); };

if (!fs.existsSync(`${OUT}/done`)) check('self-test finished', false, 'it never finished (crash or hang)');
const mp4 = `${OUT}/export.mp4`;
if (fs.existsSync(mp4)) {
  try {
    const j = JSON.parse(execFileSync('ffprobe', ['-v', 'error', '-show_entries', 'stream=codec_name,width,height,nb_frames,sample_rate,channels', '-show_entries', 'format=duration', '-of', 'json', mp4], { encoding: 'utf8' }));
    const v = j.streams.find((s) => s.codec_name === 'h264'), a = j.streams.find((s) => s.codec_name === 'aac');
    check('MP4 has picture', v && v.width === 1280 && v.height === 720 && Math.abs(+v.nb_frames - 180) <= 2, v);
    check('MP4 has sound', a && +a.sample_rate === 48000 && +a.channels === 2, a);
    check('MP4 length', Math.abs(+j.format.duration - 6) < 0.15, j.format.duration);
    const g = (f) => execFileSync('ffmpeg', ['-v', 'error', '-ss', '3', '-i', f, '-frames:v', '1', '-vf', 'scale=32:18,format=gray', '-f', 'rawvideo', '-'], { maxBuffer: 1 << 20 });
    const A = g(mp4), B = g(`${OUT}/clip.mp4`);
    let diff = 0; for (let i = 0; i < A.length; i++) diff += Math.abs(A[i] - B[i]);
    check('exported frame matches the source', A.length && diff / A.length < 12, (diff / A.length).toFixed(2));
  } catch (e) { check('reading the export', false, e.message); }
} else check('exported MP4 found', false, 'no export.mp4');
fs.writeFileSync(`${OUT}/summary.json`, JSON.stringify(results, null, 1));
const failed = results.filter((r) => !r.ok);
console.log(`\n${results.length - failed.length}/${results.length} passed`);
fs.writeFileSync(`${OUT}/exit-code`, failed.length ? '1' : '0');
