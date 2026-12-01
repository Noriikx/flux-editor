// Puts the Flux editor (src/, the same files as the PC app) into the Android app, with the Android parts added.
// Run from anywhere: node android/build-web.mjs
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, '..');
const www = path.join(here, 'app/src/main/assets/www');
const pkg = JSON.parse(fs.readFileSync(path.join(repo, 'package.json'), 'utf8'));
const version = pkg.version;

fs.rmSync(www, { recursive: true, force: true });
fs.mkdirSync(www, { recursive: true });
for (const f of fs.readdirSync(path.join(repo, 'src'))) {
  const p = path.join(repo, 'src', f);
  if (fs.statSync(p).isFile()) fs.copyFileSync(p, path.join(www, f));
}
for (const f of fs.readdirSync(path.join(here, 'web'))) fs.copyFileSync(path.join(here, 'web', f), path.join(www, f));

// functions copied from the PC app, so Android behaves exactly the same
const main = fs.readFileSync(path.join(repo, 'main.js'), 'utf8');
function grab(name) {
  const start = main.search(new RegExp('^function ' + name + '\\(', 'm'));
  if (start < 0) throw new Error('main.js has no function ' + name);
  let i = main.indexOf('{', start), depth = 0;
  for (; i < main.length; i++) {
    const c = main[i];
    if (c === '{') depth++;
    else if (c === '}') { depth--; if (depth === 0) break; }
  }
  return main.slice(start, i + 1);
}
const gen = `// made by android/build-web.mjs from main.js (Flux ${version}) - do not edit
window.__FLUX_ANDROID = { version: ${JSON.stringify(version)} };
window.__FLUX_GEN = (() => {
${grab('copyrightVerdict')}
${grab('ttsWordTimes')}
${grab('ttsTidy')}
return { copyrightVerdict, ttsWordTimes, ttsTidy };
})();
`;
fs.writeFileSync(path.join(www, 'android-gen.js'), gen);

// the page: Android scripts around the editor's own ones
let html = fs.readFileSync(path.join(www, 'index.html'), 'utf8');
const csp = "default-src 'self' data: blob:; img-src 'self' data: blob: https:; media-src 'self' blob: data: https:; style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; font-src 'self' data: blob: https:; script-src 'self' 'wasm-unsafe-eval' https://cdn.jsdelivr.net; worker-src 'self' blob:; connect-src 'self' blob: data: https:";
html = html.replace(/<meta http-equiv="Content-Security-Policy" content="[^"]*">/, `<meta http-equiv="Content-Security-Policy" content="${csp}">`);
if (!html.includes(csp)) throw new Error('CSP not replaced');
html = html.replace('<meta charset="utf-8">', '<meta charset="utf-8">\n  <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no, viewport-fit=cover">');
html = html.replace('<link rel="stylesheet" href="styles.css">', '<link rel="stylesheet" href="styles.css">\n  <link rel="stylesheet" href="android.css">\n  <script src="android-gen.js"></script>\n  <script src="android-shim.js"></script>');
html = html.replace('<script src="boot.js"></script>', '<script src="android-after.js"></script>\n  <script src="boot.js"></script>');
for (const need of ['android.css', 'android-shim.js', 'android-after.js']) if (!html.includes(need)) throw new Error('could not add ' + need);
fs.writeFileSync(path.join(www, 'index.html'), html);

// the app's version
const vj = path.join(here, 'app/src/main/java/app/fluxeditor/Version.java');
fs.writeFileSync(vj, fs.readFileSync(vj, 'utf8').replace(/NAME = "[^"]*"/, `NAME = ${JSON.stringify(version)}`));
console.log('Flux', version, 'copied into the Android app:', fs.readdirSync(www).length, 'files');
