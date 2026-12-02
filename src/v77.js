/* Flux 7.7 — small screens. On laptops with small screens (or Windows zoom at 125%/150%) the editor used to be
   wider than the window, so the right side was cut off. Now the page always fits the window, and the top bar and
   the timeline toolbar squeeze step by step (shorter names, then icons only) until everything fits. */
'use strict';
(function smallScreens() {
  // each step adds one class to <html>; we add as few as needed
  const BARS = [
    { el: () => document.getElementById('topbar'), steps: ['tb-1', 'tb-2', 'tb-3', 'tb-4'] },
    { el: () => document.querySelector('#tlToolbar .tl-tools'), steps: ['tt-1', 'tt-2', 'tt-3', 'tt-4'] },
  ];
  const root = document.documentElement;
  // too full = something sticks out past the bar's right edge (or the bar has to scroll)
  const over = (e) => {
    if (e.scrollWidth > e.clientWidth + 1) return true;
    const right = e.getBoundingClientRect().right + 1;
    for (const c of e.querySelectorAll('button, input, select, label, .project-name-wrap')) {
      if (!c.offsetParent) continue;
      if (c.getBoundingClientRect().right > right) return true;
    }
    return false;
  };
  let busy = false;
  function fit() {
    if (busy) return; busy = true;
    try {
      for (const b of BARS) {
        const e = b.el(); if (!e || !e.offsetParent) continue;
        for (const s of b.steps) root.classList.remove(s);
        for (const s of b.steps) { if (!over(e)) break; root.classList.add(s); }
      }
    } finally { busy = false; }
  }
  let raf = 0;
  const later = () => { if (!raf) raf = requestAnimationFrame(() => { raf = 0; fit(); }); };
  window.addEventListener('resize', later);
  // buttons get added by other parts of Flux after start-up, and the editor opens after the home screen
  const watch = () => {
    for (const b of BARS) { const e = b.el(); if (e) new MutationObserver(later).observe(e, { childList: true, subtree: true }); }
    new MutationObserver(later).observe(document.body, { attributes: true, attributeFilter: ['class'] });
    if (window.ResizeObserver) for (const b of BARS) { const e = b.el(); if (e) new ResizeObserver(later).observe(e); }
    later(); setTimeout(fit, 500); setTimeout(fit, 2000);
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', watch); else watch();
  if (document.fonts && document.fonts.ready) document.fonts.ready.then(later);
  window.fluxFitBars = fit;
})();
