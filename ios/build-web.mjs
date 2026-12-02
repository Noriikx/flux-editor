// Puts the Flux editor (src/, the same files as the PC app) into the iPhone/iPad app, with the phone parts
// shared with Android (android/web) and the iOS bridge (ios/web). Run from anywhere: node ios/build-web.mjs
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, '..');
const www = path.join(here, 'www');
const pkg = JSON.parse(fs.readFileSync(path.join(repo, 'package.json'), 'utf8'));
const version = pkg.version;

fs.rmSync(www, { recursive: true, force: true });
fs.mkdirSync(www, { recursive: true });
const copyDir = (d) => { for (const f of fs.readdirSync(d)) { const p = path.join(d, f); if (fs.statSync(p).isFile()) fs.copyFileSync(p, path.join(www, f)); } };
copyDir(path.join(repo, 'src'));
copyDir(path.join(repo, 'android', 'web'));
copyDir(path.join(here, 'web'));
fs.copyFileSync(path.join(here, 'test', 'selftest.js'), path.join(www, 'selftest.js'));

// functions copied from the PC app, so phones behave exactly the same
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
fs.writeFileSync(path.join(www, 'android-gen.js'), `// made by ios/build-web.mjs from main.js (Flux ${version}) - do not edit
window.__FLUX_ANDROID = { version: ${JSON.stringify(version)} };
window.__FLUX_GEN = (() => {
${grab('copyrightVerdict')}
${grab('ttsWordTimes')}
${grab('ttsTidy')}
return { copyrightVerdict, ttsWordTimes, ttsTidy };
})();
`);

let html = fs.readFileSync(path.join(www, 'index.html'), 'utf8');
const csp = "default-src 'self' data: blob:; img-src 'self' data: blob: https:; media-src 'self' blob: data: https:; style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; font-src 'self' data: blob: https:; script-src 'self' 'wasm-unsafe-eval' 'unsafe-eval' https://cdn.jsdelivr.net; worker-src 'self' blob:; connect-src 'self' blob: data: https:";
html = html.replace(/<meta http-equiv="Content-Security-Policy" content="[^"]*">/, `<meta http-equiv="Content-Security-Policy" content="${csp}">`);
if (!html.includes(csp)) throw new Error('CSP not replaced');
html = html.replace('<meta charset="utf-8">', '<meta charset="utf-8">\n  <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no, viewport-fit=cover">');
html = html.replace('<link rel="stylesheet" href="styles.css">', '<link rel="stylesheet" href="styles.css">\n  <link rel="stylesheet" href="android.css">\n  <link rel="stylesheet" href="ios.css">\n  <script src="ios-native.js"></script>\n  <script src="android-gen.js"></script>\n  <script src="android-shim.js"></script>');
html = html.replace('<script src="boot.js"></script>', '<script src="android-after.js"></script>\n  <script src="ios-after.js"></script>\n  <script src="boot.js"></script>');
for (const need of ['ios.css', 'ios-native.js', 'android-shim.js', 'android-after.js', 'ios-after.js']) if (!html.includes(need)) throw new Error('could not add ' + need);
fs.writeFileSync(path.join(www, 'index.html'), html);
fs.writeFileSync(path.join(here, 'version.txt'), version);
console.log('Flux', version, 'copied into the iPhone app:', fs.readdirSync(www).length, 'files');
