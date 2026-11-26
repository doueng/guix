// A throwaway flatpak Chrome with an unpacked extension loaded, for tests in the test display:
//   node chrome.mjs PROFILE-DIR EXTENSION-DIR
// prints READY once Chrome took the extension, and quits Chrome when its stdin closes. Chrome only loads an unpacked
// extension from the command line through DevTools (--load-extension no longer works), hence the pipe.
import { spawn } from 'node:child_process';
import { dirname } from 'node:path';

const [profile, ext] = process.argv.slice(2);
const chrome = spawn('flatpak', ['run', '--no-documents-portal', `--filesystem=${dirname(profile)}`, `--filesystem=${dirname(ext)}`,
  'com.google.Chrome', '--ozone-platform=wayland', `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check',
  '--disable-gpu', '--remote-debugging-pipe', '--enable-unsafe-extension-debugging', 'about:blank'],
  { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] });
let buf = '';
chrome.stdio[4].on('data', (d) => {
  buf += d;
  for (let i; (i = buf.indexOf('\0')) >= 0; buf = buf.slice(i + 1)) {
    const m = JSON.parse(buf.slice(0, i));
    if (m.id === 1) {
      if (m.error) { console.error('chrome.mjs:', m.error.message); process.exit(1); }
      console.log('READY');
    }
  }
});
chrome.stdio[3].write(JSON.stringify({ id: 1, method: 'Extensions.loadUnpacked', params: { path: ext } }) + '\0');
process.stdin.resume();
process.stdin.on('end', () => { chrome.kill('SIGTERM'); setTimeout(() => process.exit(0), 1000); });
chrome.on('exit', () => process.exit(0));
