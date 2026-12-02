/* Flux for iPhone & iPad — the same window.FluxNative the Android app has, so the shared phone layer
   (android-shim.js / android-after.js) works unchanged. Every call goes to the app (Swift) through a
   synchronous prompt() that the app answers itself; slow jobs answer later through window.__fluxCb. */
(() => {
  'use strict';
  if (!/FluxIOS/.test(navigator.userAgent)) return;
  window.__FLUX_IOS = true;
  const call = (m, a) => {
    const r = window.prompt('\u0001flux', JSON.stringify({ m, a }));
    if (r == null || r === '') return undefined;
    const o = JSON.parse(r);
    if (o.e) console.warn('Flux bridge:', m, o.e);
    return o.v;
  };
  window.FluxNative = new Proxy({}, { get: (_, m) => (typeof m === 'string' ? (...a) => call(m, a) : undefined) });
})();
