/* Flux for iPhone & iPad — after the editor has loaded.
   Export: the editor draws every frame, and the iPhone's own H.264 encoder (the one the Camera uses) makes the
   video - WebKit's VideoEncoder isn't reliable on every iPhone. Frames go across as JPEGs. */
(() => {
  'use strict';
  if (!window.__FLUX_IOS || typeof renderFrames !== 'function') return;
  const A = window.__fluxAndroid;
  if (!A || !A.N) return;
  const N = A.N;
  const toB64 = (blob) => new Promise((ok, bad) => {
    const r = new FileReader();
    r.onload = () => { const s = String(r.result); ok(s.slice(s.indexOf(',') + 1)); };
    r.onerror = () => bad(r.error);
    r.readAsDataURL(blob);
  });
  const jpeg = (cv, q) => new Promise((ok) => cv.toBlob(ok, 'image/jpeg', q));
  renderFrames = async function (job, onProgress) {
    const { r0, fps, w, h, frames } = job;
    const bpp = { high: 0.22, standard: 0.13, small: 0.07 }[job.quality] || 0.13;
    if (!N.encBegin(w, h, fps, Math.round(w * h * fps * bpp))) throw new Error('The iPhone’s video encoder couldn’t start.');
    try { N.keepAwake(true); } catch {}
    const pv = job.pv && job.pv.isConnected ? job.pv.getContext('2d') : null;
    // the frame sent to the phone is exactly the export size
    const out = document.createElement('canvas'); out.width = w; out.height = h;
    const og = out.getContext('2d', { alpha: false });
    const q = job.quality === 'high' ? 0.95 : job.quality === 'small' ? 0.85 : 0.92;
    try {
      let sending = Promise.resolve();
      for (let i = 0; i < frames; i++) {
        if (job.cancelled) break;
        const t = r0 + i / fps;
        state.time = t;
        rt.layout = computeLayout();
        await xfPrepare(job, t);
        await prepareFrame(t);
        render();
        og.drawImage(canvas, 0, 0, w, h);
        const blob = await jpeg(out, q);
        if (!blob) throw new Error('A frame couldn’t be made.');
        const b64 = await toB64(blob);
        await sending;
        if (!N.encFrame(b64)) throw new Error('The iPhone’s video encoder stopped. Try a smaller size.');
        if (i % 6 === 0) {
          onProgress(i / frames);
          if (pv) { try { pv.drawImage(canvas, 0, 0, job.pv.width, job.pv.height); } catch {} }
          await new Promise((r) => setTimeout(r, 0));
        }
      }
    } finally {
      xfCloseAll(job);
      try { N.keepAwake(false); } catch {}
    }
    onProgress(1);
  };
})();
