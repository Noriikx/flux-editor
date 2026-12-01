// Flux for Android: speech to text (Whisper) and subtitle translation (Opus-MT) running on the phone,
// in the background so the editor never freezes. The models download once and are kept.
const TF = 'https://cdn.jsdelivr.net/npm/@huggingface/transformers@3.8.1/dist/transformers.min.js';
let T = null;
const pipes = new Map();
async function lib() {
  if (!T) { T = await import(TF); T.env.allowLocalModels = false; T.env.useBrowserCache = true; }
  return T;
}
async function getPipe(task, name, id) {
  const key = task + '|' + name;
  if (pipes.has(key)) return pipes.get(key);
  const L = await lib();
  const files = {};
  const p = L.pipeline(task, name, {
    dtype: 'q8', device: 'wasm',
    progress_callback: (x) => {
      if (x.status === 'progress' && x.total) {
        files[x.file] = [x.loaded, x.total];
        const all = Object.values(files);
        self.postMessage({ id, type: 'progress', p: all.reduce((a, f) => a + f[0], 0) / all.reduce((a, f) => a + f[1], 0) });
      }
    }
  });
  pipes.set(key, p);
  p.catch(() => pipes.delete(key));
  // keep memory sensible on phones: at most two models loaded
  if (pipes.size > 2) { const k = pipes.keys().next().value; if (k !== key) { const old = pipes.get(k); pipes.delete(k); old.then((x) => x.dispose && x.dispose()).catch(() => {}); } }
  return p;
}
self.onmessage = async (e) => {
  const m = e.data;
  try {
    if (m.type === 'asr') {
      const asr = await getPipe('automatic-speech-recognition', 'Xenova/whisper-' + m.size, m.id);
      self.postMessage({ id: m.id, type: 'progress', stage: 'listen' });
      const opts = { chunk_length_s: 30, stride_length_s: 5, task: 'transcribe' };
      if (m.language) opts.language = m.language;
      let out, wordLevel = true;
      try { out = await asr(m.audio, { ...opts, return_timestamps: 'word' }); }
      catch { wordLevel = false; out = await asr(m.audio, { ...opts, return_timestamps: true }); }
      self.postMessage({ id: m.id, ok: true, wordLevel, chunks: (out.chunks || []).map((c) => ({ text: c.text, timestamp: c.timestamp })) });
    } else if (m.type === 'translate') {
      const tr = await getPipe('translation', 'Xenova/opus-mt-' + m.pair, m.id);
      const res = await tr(m.texts, { max_new_tokens: 256 });
      self.postMessage({ id: m.id, ok: true, texts: (Array.isArray(res) ? res : [res]).map((r) => (r && r.translation_text) || '') });
    } else self.postMessage({ id: m.id, ok: false, error: 'unknown job' });
  } catch (err) {
    self.postMessage({ id: m.id, ok: false, error: String((err && err.message) || err) });
  }
};
