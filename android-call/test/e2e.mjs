// Наскрізна перевірка: звонилка в емуляторі ↔ справжня Радовалка в Chrome, між ними справжній worker.js у памʼяті.
// node e2e.mjs <тека raduvalka> <куди знімки>; емулятор уже запущений, debug-збірка встановлена з дозволами
import { createServer } from 'node:http';
import { DatabaseSync } from 'node:sqlite';
import { spawn, execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync, mkdirSync, appendFileSync } from 'node:fs';
import { resolve, extname } from 'node:path';
import { pathToFileURL } from 'node:url';
import assert from 'node:assert';

const ROOT = resolve(process.argv[2]);
const OUT = resolve(process.argv[3]);
mkdirSync(OUT, { recursive: true });
const wait = (ms) => new Promise((r) => setTimeout(r, ms));
const APP = 'ua.vitaliylobko.raduvalka.call';
const KEY_VIN = 'kvin-aaaaaaaaaaaaaaaaaaaaaa';
const KEY_VONA = 'kvona-aaaaaaaaaaaaaaaaaaaaa';
const SECRET = 'A'.repeat(43); // описи дзвінка йдуть зашифровані, як у справжніх посиланнях

// ── Сервер Радовалки й сама Радовалка
const worker = (await import(pathToFileURL(`${ROOT}/worker/worker.js`))).default;
const sql = new DatabaseSync(':memory:');
const stmt = (q, a = []) => ({ bind: (...x) => stmt(q, x), first: async (c) => { const r = sql.prepare(q).get(...a); return r ? (c ? r[c] : { ...r }) : null; }, all: async () => ({ results: sql.prepare(q).all(...a) }), run: async () => ({ success: true, meta: { changes: sql.prepare(q).run(...a).changes } }), exec: () => sql.prepare(q).run(...a) });
const env = { DB: { prepare: (q) => stmt(q), batch: async (l) => { l.forEach((s) => s.exec()); return l.map(() => ({ success: true })); } }, KEY_VIN, KEY_VONA, APP_WAIT: 25000, DEVICES: '1', SECRET_ENROL: '1' }; // емулятор повільний: підтвердження чекаємо довше
// Чим телефон стукає на сервер: своїм токеном пристрою чи ключем із посилання (успішні відповіді)
const phoneAuth = { token: 0, key: 0, denied: 0, seen: new Set() };
const vapid = await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, true, ['sign']);
env.VAPID_PRIVATE = JSON.stringify(await crypto.subtle.exportKey('jwk', vapid.privateKey));
createServer(async (req, res) => {
  if (req.url === '/app.apk') { const b = readFileSync('android-call/app/build/outputs/apk/debug/app-debug.apk'); res.writeHead(200, { 'content-length': b.length }); res.end(b); return; }
  const chunks = [];
  for await (const c of req) chunks.push(c);
  const out = await worker.fetch(new Request(`http://127.0.0.1:8787${req.url}`, { method: req.method, headers: req.headers, body: chunks.length ? Buffer.concat(chunks) : undefined }), env, { waitUntil: (p) => p?.catch?.((e) => console.error('waitUntil', e.message)) });
  if (req.url.includes('/call') && req.method === 'POST') console.log('  api', req.url, out.status);
  if (/okhttp/i.test(req.headers['user-agent'] || '') && out.status === 403) phoneAuth.denied++;
  if (/okhttp/i.test(req.headers['user-agent'] || '') && out.ok) phoneAuth[/^Bearer (test-)?dev-/.test(req.headers.authorization || '') ? 'token' : 'key']++;
  if (/okhttp/i.test(req.headers['user-agent'] || '') && out.ok) phoneAuth.seen.add(req.headers.authorization || '');
  res.writeHead(out.status, Object.fromEntries(out.headers));
  res.end(Buffer.from(await out.arrayBuffer()));
}).listen(8787, '127.0.0.1');
const MIME = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.json': 'application/json', '.webmanifest': 'application/manifest+json' };
createServer((req, res) => {
  const p = decodeURIComponent(new URL(req.url, 'http://x').pathname);
  try { const b = readFileSync(`${ROOT}${p.endsWith('/') ? `${p}index.html` : p}`); res.writeHead(200, { 'content-type': MIME[extname(p) || '.html'] || 'application/octet-stream' }); res.end(b); } catch { res.writeHead(404); res.end(); }
}).listen(8102, '127.0.0.1');

// ── Телефон
const adbRaw = (...a) => execFileSync('adb', a, { maxBuffer: 1e8 });
// Перед кожним очищенням журналу — зберегти його й упасти тут, якщо застосунок «не відповідав»
const adb = (...a) => {
  if (a[0] === 'logcat' && a[1] === '-c') {
    const all = adbRaw('logcat', '-d').toString();
    appendFileSync(`${OUT}/logcat-all.txt`, `\n===== ${new Date().toISOString()}\n${all}`);
    if (all.includes(`ANR in ${APP}`)) throw new Error('застосунок «не відповідає» (ANR) — дивись logcat-all.txt');
  }
  return adbRaw(...a);
};
const phone = (f) => writeFileSync(`${OUT}/${f}.png`, adb('exec-out', 'screencap', '-p'));
const log = () => adb('logcat', '-d', '-s', 'Raduvalka:*', 'AndroidRuntime:E').toString();
// Так само, як Радовалка: намір raduvalka-call://go з ключем і дією
const open = (call, id = '0', extra = []) => { adb('logcat', '-c'); adb('shell', 'am', 'force-stop', APP); adb('shell', 'am', 'start', '-a', 'android.intent.action.VIEW', '-c', 'android.intent.category.BROWSABLE', '-d', 'raduvalka-call://go', '-p', APP, '--es', 'key', `${KEY_VIN}.${SECRET}`, '--es', 'api', 'http://10.0.2.2:8787', ...(call ? ['--es', 'call', call, '--es', 'id', String(id)] : []), ...extra); };
// Видима кнопка за написом (uiautomator не дочекається спокою екрана: годинник розмови йде щосекунди)
const tap = (text) => adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`, '--es', 'tap', text);
// Кнопка розмови зі шторки чи мінівіконця — той самий намір, що й у справжньої кнопки
const note = (what) => adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`, '--es', 'note', what);
const shade = async (re, what) => { for (let i = 0; i < 20; i++) { if (re.test(adb('shell', 'dumpsys', 'notification', '--noredact').toString())) return; await wait(500); } throw new Error(`шторка: не дочекались ${what}`); };
// Мобільні дані емулятора: після «звичайного дзвінка» піднімаються не одразу — без них Wi-Fi нема на що змінити
// Фокус за самим InputDispatcher (не за WindowManager): кому підуть кнопки. Не наш — зберегти журнал фокусу з причинами й упасти тут
const focusDump = () => { const t = adbRaw('shell', 'dumpsys', 'input').toString(); const i = t.indexOf('FocusedApplications:'); return i < 0 ? '' : t.slice(i, i + 900); };
const focusOk = async (where) => {
  // Меню мінівіконця може вкрасти фокус через ~0,2 с після розгортання, а Звонилка повертає його за ~1,7 с:
  // судимо лише фокус, що протримався три проби поспіль після 2 с
  let d = '';
  await wait(2000);
  for (let i = 0, ok = 0; i < 16; i++) {
    d = focusDump();
    if (!d) { console.log('   фокус: dumpsys input без FocusedApplications'); return; }
    const w = d.slice(d.indexOf('FocusedWindows:'), d.indexOf('FocusedWindows:') + 300);
    ok = /raduvalka\.call/.test(w) ? ok + 1 : 0;
    if (ok === 3) { if (/refocus/.test(log())) console.log(`   фокус: ${where} — Звонилка повернула собі фокус (refocus)`); return; }
    await wait(500);
  }
  let ev = '';
  try { ev = adbRaw('logcat', '-b', 'events', '-d').toString().split('\n').filter((l) => /focus/i.test(l)).slice(-80).join('\n'); } catch (e) { ev = e.message; }
  writeFileSync(`${OUT}/focus-${where}.txt`, `${d}\n\n== events focus\n${ev}\n\n== window\n${adbRaw('shell', 'dumpsys', 'window').toString().split('\n').filter((l) => /mCurrentFocus|mFocusedApp|mFocusedWindow/.test(l)).join('\n')}`);
  throw new Error(`фокус не у Звонилки: ${where} — дивись focus-${where}.txt`);
};
const cellUp = async () => {
  adb('shell', 'svc', 'data', 'enable');
  for (let i = 0; i < 60; i++) { if (/mDataConnectionState=2/.test(adb('shell', 'dumpsys', 'telephony.registry').toString())) return; await wait(500); }
  console.log('   ⚠ мобільні дані так і не піднялись');
};
const phoneSays = async (re, what, ms = 30000) => { const t = Date.now(); while (Date.now() - t < ms) { if (re.test(log())) return; await wait(500); } throw new Error(`телефон: не дочекались ${what}`); };

// ── Радовалка в Chrome
const chrome = spawn(process.env.CHROME || 'google-chrome', ['--headless=new', '--no-sandbox', '--remote-debugging-port=9361', `--user-data-dir=${OUT}/chrome`, '--window-size=390,844', '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream', '--autoplay-policy=no-user-gesture-required', 'about:blank']);
let tabs;
for (let i = 0; i < 80 && !tabs; i++) try { tabs = await (await fetch('http://127.0.0.1:9361/json')).json(); } catch { await wait(250); }
const ws = new WebSocket(tabs.find((t) => t.type === 'page').webSocketDebuggerUrl);
await new Promise((r) => ws.addEventListener('open', r));
let n = 0;
const pend = new Map();
ws.addEventListener('message', (m) => { const d = JSON.parse(m.data); pend.get(d.id)?.(d); pend.delete(d.id); });
const cmd = (method, params = {}) => new Promise((r) => { const id = ++n; pend.set(id, r); ws.send(JSON.stringify({ id, method, params })); });
const js = async (e) => { const r = await cmd('Runtime.evaluate', { expression: e, awaitPromise: true, returnByValue: true, userGesture: true }); if (r.error || r.result.exceptionDetails) throw new Error(JSON.stringify(r).slice(0, 500)); return r.result.result.value; };
const until = async (e, what, ms = 30000) => { const t = Date.now(); while (Date.now() - t < ms) { if (await js(e)) return; await wait(250); } throw new Error(`Радовалка: не дочекались ${what}`); };
const shot = async (f) => writeFileSync(`${OUT}/${f}.png`, Buffer.from((await cmd('Page.captureScreenshot')).result.data, 'base64'));
const mode = (m) => `document.querySelector('.call')?.dataset.mode === '${m}'`;
// Що долетіло до Радовалки і що телефон підтвердив про її звук та картинку
const stats = () => js(`(async () => { const o = { in: {}, out: {} }; (await window.radovalkaCall.c.pc.getStats()).forEach((r) => {
  if (r.type === 'inbound-rtp') o.in[r.kind] = r.kind === 'video' ? r.framesDecoded : r.packetsReceived;
  if (r.type === 'remote-inbound-rtp') o.out[r.kind] = r.packetsLost; }); return o; })()`);

let failed = false;
// Повільний емулятор буває ще при завантаженні показує «Pixel Launcher не відповідає» — прибрати, щоб вікно не заважало
try { adb('shell', 'am', 'broadcast', '-a', 'android.intent.action.CLOSE_SYSTEM_DIALOGS'); } catch { /* не критично */ }
try {
  await cmd('Page.enable');
  await cmd('Emulation.setDeviceMetricsOverride', { width: 390, height: 844, deviceScaleFactor: 1, mobile: true });
  await cmd('Page.navigate', { url: 'http://127.0.0.1:8102/' });
  await wait(1500);
  const day = new Intl.DateTimeFormat('en-CA', { timeZone: 'Europe/Kyiv' }).format(new Date());
  await js(`localStorage.setItem('radovalka:key', '${KEY_VONA}'); localStorage.setItem('radovalka:secret', '${SECRET}'); localStorage.setItem('radovalka:call-debug', '1'); localStorage.setItem('radovalka:welcomed', '1'); localStorage.setItem('radovalka:cookie:vona', '${day}'); localStorage.setItem('radovalka:toured', '1'); localStorage.setItem('radovalka:push-ask', String(Date.now())); localStorage.setItem('radovalka:place', '1'); localStorage.setItem('radovalka:secrets', JSON.stringify({ n: 999, day: '' })); localStorage.setItem('radovalka:mood-tip', '1'); localStorage.setItem('radovalka:devices', '1')`);
  await cmd('Page.navigate', { url: 'http://127.0.0.1:8102/' });
  await wait(5000);
  await js(`document.querySelectorAll('.welcome, .update-pill, .tour, .cookie-layer, .push-ask').forEach((e) => e.remove())`);
  // Відбиток доказу секрету закріплює наперед «браузер» (WebCrypto, як js/devices.js): звонилка мусить порахувати той самий
  const raw = await crypto.subtle.importKey('raw', Buffer.from(SECRET, 'base64url'), 'HKDF', false, ['deriveBits']);
  const proof = Buffer.from(await crypto.subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(0), info: new TextEncoder().encode('radovalka-verify-v1') }, raw, 256)).toString('base64url');
  const ph = Buffer.from(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(proof))).toString('hex');
  // Радовалка в Chrome (теж пристрій) могла закріпити його раніше — тоді звіряємо, що той самий
  sql.prepare('INSERT OR IGNORE INTO docs (k, v, updated) VALUES (?, ?, ?)').run('seal-verify', JSON.stringify({ h: ph, at: 1 }), 1);
  assert.equal(JSON.parse(sql.prepare("SELECT v FROM docs WHERE k = 'seal-verify'").get().v).h, ph, 'Радовалка в Chrome порахувала доказ інакше');
  const dialers = () => sql.prepare("SELECT * FROM devices WHERE side = 'vin' AND name = 'Android · Звонилка'").all();

  console.log('1. Звонилка дзвонить з відео, Радовалка відповідає');
  open('video');
  await phoneSays(/phase CALLING/, 'набору', 20000).catch(() => {});
  await js(`document.dispatchEvent(new Event('visibilitychange'))`);
  for (let i = 0; i < 20 && !(await js(mode('incoming'))); i++) { await wait(1500); await js(`document.dispatchEvent(new Event('visibilitychange'))`); }
  await until(mode('incoming'), 'вхідного', 5000);
  phone('1-phone-calling');
  await js(`document.querySelector('.call-accept').click()`);
  await until(mode('live'), 'розмови');
  await phoneSays(/phase LIVE/, 'розмови');
  await wait(8000);
  const a = await stats();
  console.log('  ', JSON.stringify(a));
  phone('1-phone-live'); await shot('1-web-live');
  assert(a.in.audio > 50 && a.in.video > 10, 'звук або картинка з телефона не дійшли');
  assert('audio' in a.out && 'video' in a.out, 'телефон не отримує звук або картинку');
  tap('Камера'); await wait(2500); await shot('1-web-phone-cam-off');
  tap('Камера'); await wait(1500); tap('Громко'); await wait(1500); phone('1-phone-buttons');
  tap('Ещё'); await wait(600); tap('Робот'); await phoneSays(/voice Робот/, 'смішного голосу', 5000); await wait(800); phone('1-phone-voice');
  const heard = await stats();
  await wait(2000);
  assert((await stats()).in.audio > heard.in.audio + 20, 'зі смішним голосом звук не йде');
  tap('Ещё'); await wait(600); tap('Обычный'); await phoneSays(/voice обычный/, 'звичайного голосу', 5000);
  // Своє віконце — вліво донизу (pixel_4: 1080×2280, віконце вгорі праворуч)
  adb('shell', 'input', 'swipe', '890', '240', '300', '1100', '600');
  await phoneSays(/self at /, 'перетягування віконця', 5000); await wait(500); phone('1-phone-drag');
  const [, sx, sy] = /self at (\d+),(\d+)/.exec(log());
  assert(+sx < 300 && +sy > 700, `віконце не там: ${sx},${sy}`);
  const b = await stats();
  await wait(2000);
  assert((await stats()).in.video > b.in.video, 'після вимкнення камера не ожила');

  console.log('   шторка: «Завершить» і мікрофон');
  await shade(/Выключить микрофон/, 'кнопки мікрофона');
  await shade(/CallStyle/, 'вигляду дзвінка');
  adb('shell', 'cmd', 'statusbar', 'expand-notifications'); await wait(6000); phone('1-phone-shade'); adb('shell', 'cmd', 'statusbar', 'collapse');
  note('mic'); await phoneSays(/mic false/, 'вимкненого мікрофона', 10000);
  await shade(/Включить микрофон/, '«Включить микрофон»');
  phone('1-phone-mic-off');
  note('mic'); await phoneSays(/mic false[\s\S]*mic true/, 'мікрофона знову', 10000);

  console.log('   гучність: нижче мінімуму — ще три тихі ступені, далі тиша');
  for (let i = 0; i < 16; i++) { adb('shell', 'input', 'keyevent', 'VOLUME_DOWN'); await wait(250); }
  await phoneSays(/volume soft 3 /, 'найтихішої ступені', 15000);
  await phoneSays(/hushed true/, 'тиші', 15000);
  phone('1-phone-soft');
  for (let i = 0; i < 5; i++) { adb('shell', 'input', 'keyevent', 'VOLUME_UP'); await wait(250); }
  await phoneSays(/hushed false/, 'звуку після тиші', 15000);

  console.log('   мінівіконце');
  adb('shell', 'input', 'keyevent', 'HOME');
  await phoneSays(/pip true/, 'мінівіконця', 15000);
  await wait(4000); phone('1-phone-pip');
  const small = await stats();
  await wait(2000);
  assert((await stats()).in.audio > small.in.audio + 20, 'у мінівіконці звук не йде');
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`);
  await phoneSays(/pip false/, 'повного екрана', 15000);
  await focusOk('pip1');
  await wait(3000); phone('1-phone-pip-back');

  console.log('   гра посеред розмови: вона кличе — у Звонилці «Зовёт играть», тап — мінівіконце й та сама гра');
  adb('logcat', '-c');
  assert.equal(await js(`import(new URL('js/api.js', location.href).href).then((m) => m.send('call/game', 'POST', { game: 'c4' })).then((r) => r.ok)`), true, 'сервер не прийняв запрошення');
  await phoneSays(/invite c4/, 'запрошення', 15000);
  await wait(1500); phone('1-phone-invite');
  tap('Зовёт играть: Четыре в ряд · Играть');
  await phoneSays(/play duel:c4/, 'переходу до гри', 10000);
  await phoneSays(/pip true/, 'мінівіконця з грою', 15000);
  await wait(4000); phone('1-phone-invite-pip');
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`);
  await phoneSays(/pip false/, 'повного екрана після гри', 15000);
  await focusOk('pip2');
  await wait(2000);
  assert(!/Зовёт играть/.test(adb('shell', 'dumpsys', 'notification', '--noredact').toString()), 'запрошення лишилось у шторці після «Играть»');
  adb('logcat', '-c');
  tap('Ещё'); await wait(2500); phone('1-phone-more-game');
  tap('Играть вместе');
  await phoneSays(/play games:call/, '«Играть вместе»', 10000);
  await phoneSays(/pip true/, 'мінівіконця з іграми', 15000);
  // Розгортати лише після анімації згортання: інакше Android 12 лишає вікно в мінівіконці без фокусу, і будь-яка кнопка — ANR
  await wait(4000);
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`);
  await phoneSays(/pip false/, 'повного екрана після ігор', 15000);
  await focusOk('pip3');
  // Закрити Chrome посеред анімації розгортання — те саме вікно без фокусу, що й вище; спершу дочекатись кінця
  await wait(3000);
  // Chrome емулятора (перший запуск) лишається жити й забирає процесор у й так повільного емулятора — прибрати
  adb('shell', 'am', 'force-stop', 'com.android.chrome');
  await wait(2000);

  console.log('   звичайний дзвінок посеред розмови');
  adb('emu', 'gsm', 'call', '5551234'); await wait(7000); phone('1-phone-gsm-ring');
  assert(!/hold true/.test(log()), 'розмова стала на паузу ще до відповіді');
  await focusOk('gsm');
  adb('shell', 'input', 'keyevent', 'CALL');
  await phoneSays(/hold true/, 'паузи на час звичайного дзвінка', 25000);
  await wait(4000);
  const paused = await stats();
  await wait(2000);
  assert((await stats()).in.video <= paused.in.video + 2, 'камера знімає й на паузі');
  await shot('1-web-hold');
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`); await wait(4000); phone('1-phone-hold');
  adb('emu', 'gsm', 'cancel', '5551234');
  await phoneSays(/hold false/, 'продовження розмови', 15000);
  await wait(3000);
  const back = await stats();
  await wait(2500);
  const on = await stats();
  console.log('   після паузи', JSON.stringify(back), JSON.stringify(on));
  assert(on.in.audio > back.in.audio + 20 && on.in.video > back.in.video, 'після звичайного дзвінка розмова не ожила');
  phone('1-phone-resumed');

  console.log('   показ екрана');
  adb('shell', 'appops', 'set', APP, 'PROJECT_MEDIA', 'allow'); // відповідь «Начать» на запит Android
  tap('Ещё'); await wait(1500); phone('1-phone-more');
  tap('Показать экран');
  await phoneSays(/screen true/, 'показу екрана', 15000);
  await until(`document.querySelector('.call')?.classList.contains('is-screen')`, 'ознаки показу екрана', 10000);
  const film = (await stats()).in.video;
  await wait(5000); phone('1-phone-screen'); await shot('1-web-screen');
  assert((await stats()).in.video > film, 'екран не дійшов');
  tap('Ещё'); await wait(1000); tap('Убрать экран');
  await phoneSays(/screen false/, 'кінця показу', 10000);
  await until(`!document.querySelector('.call')?.classList.contains('is-screen')`, 'камери замість екрана', 10000);

  console.log('   поворот');
  adb('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0');
  adb('shell', 'settings', 'put', 'system', 'user_rotation', '1');
  await phoneSays(/wide true/, 'повороту', 15000);
  await wait(3000); phone('1-phone-wide');
  tap('Ещё'); await wait(2500); phone('1-phone-wide-more');
  adb('shell', 'settings', 'put', 'system', 'user_rotation', '0');
  await phoneSays(/wide true[\s\S]*wide false/, 'повороту назад', 15000);

  console.log('   зникає Wi-Fi: розмова переходить на мобільний');
  await cellUp();
  adb('logcat', '-c');
  adb('shell', 'svc', 'wifi', 'disable');
  await phoneSays(/net moved/, 'іншої мережі', 30000);
  const since = Date.now();
  let heard1 = (await stats()).in.audio;
  let gap = 0;
  for (let i = 0; i < 60; i++) { await wait(500); const x = (await stats()).in.audio; if (x > heard1 + 10) { gap = Date.now() - since; break; } heard1 = Math.max(heard1, x); }
  console.log('   звук після зміни мережі через', gap, 'мс');
  assert(gap > 0, 'після зміни мережі розмова не ожила');
  await wait(4000);
  assert.equal(await js(`document.querySelector('.call')?.dataset.mode`), 'live', 'розмова не пережила зміну мережі');
  adb('shell', 'svc', 'wifi', 'enable');
  await wait(8000);
  const wifi = (await stats()).in.audio;
  await wait(3000);
  assert((await stats()).in.audio > wifi + 20, 'після повернення Wi-Fi звуку нема');

  console.log('   кінець розмови в мінівіконці');
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`); await wait(1500);
  adb('logcat', '-c');
  adb('shell', 'input', 'keyevent', 'HOME');
  await phoneSays(/pip true/, 'мінівіконця вдруге', 15000);
  await js(`document.querySelector('.call-end').click()`);
  await phoneSays(/phase ENDED/, 'кінця в мінівіконці', 10000);
  await wait(4000); phone('1-phone-pip-ended');
  const seen = () => adb('shell', 'dumpsys', 'activity', 'activities').toString().split('\n').filter((l) => /ResumedActivity|VisibleActivity/.test(l)).join('\n');
  console.log('  ', seen().trim());
  assert(!seen().includes(APP), 'порожнє мінівіконце лишилось');
  adb('logcat', '-c');
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`); await wait(5000); phone('1-phone-after-pip');
  assert(seen().includes(APP) && !/pip true/.test(log()), 'після мінівіконця застосунок не відкрився на весь екран');
  open(); await wait(2500);
  await until(`!document.querySelector('.call') || ${mode('end')} || document.querySelector('.call-status')?.textContent.includes('завершён')`, 'кінця', 8000);
  await wait(4000);
  phone('1-phone-ended');
  console.log('   пристрій:', JSON.stringify(dialers().map((d) => d.state)), 'запити телефона', JSON.stringify(phoneAuth));
  assert(dialers().length === 1 && dialers()[0].state === 'ok', 'звонилка не стала своїм пристроєм');
  assert(phoneAuth.token > 0, 'звонилка ходить ключем, а не своїм токеном');

  console.log('2. Радовалка дзвонить голосом, звонилка відповідає');
  await until(`!!document.querySelector('.chat-call.is-voice') && !document.querySelector('.call')`, 'кнопки дзвінка');
  await js(`document.querySelector('.chat-call.is-voice').click()`);
  let ring;
  for (let i = 0; i < 40 && !ring; i++) { await wait(500); ring = (await (await fetch('http://127.0.0.1:8787/api/call', { headers: { authorization: `Bearer ${KEY_VIN}` } })).json()).call; if (ring?.state !== 'ring') ring = null; }
  assert(ring.offer.startsWith('e1.'), 'Радовалка не зашифрувала дзвінок — перевірка не та');
  open('answer', ring.id);
  await until(mode('live'), 'розмови', 40000);
  await phoneSays(/phase LIVE/, 'розмови');
  await wait(6000);
  const c = await stats();
  console.log('  ', JSON.stringify(c));
  phone('2-phone-live'); await shot('2-web-live');
  assert(c.in.audio > 50 && 'audio' in c.out, 'звук не дійшов');
  tap('Камера');
  await wait(6000);
  const d = await stats();
  phone('2-phone-cam'); await shot('2-web-cam');
  assert(d.in.video > 10, 'камера посеред голосового не дійшла');

  console.log('   зникає Wi-Fi у того, кому дзвонили: Радовалка переподключається одразу, не чекаючи обриву');
  await cellUp();
  adb('logcat', '-c');
  adb('shell', 'svc', 'wifi', 'disable');
  await phoneSays(/net moved/, 'іншої мережі', 30000);
  const since2 = Date.now();
  await until(`window.radovalkaCall?.c.n >= 1`, 'нового обміну від Радовалки', 15000);
  let heard2 = (await stats()).in.audio;
  let gap2 = 0;
  for (let i = 0; i < 60; i++) { await wait(500); const x = (await stats()).in.audio; if (x > heard2 + 10) { gap2 = Date.now() - since2; break; } heard2 = Math.max(heard2, x); }
  console.log('   звук після зміни мережі в того, кому дзвонили, через', gap2, 'мс');
  assert(gap2 > 0, 'після зміни мережі в того, кому дзвонили, розмова не ожила');
  assert.equal(await js(mode('live')), true, 'розмова не пережила зміну мережі');
  adb('shell', 'svc', 'wifi', 'enable');
  await wait(8000);
  note('hang');
  await phoneSays(/phase ENDED/, 'кінця', 10000);
  await until(`!document.querySelector('.call') || ${mode('end')} || document.querySelector('.call-status')?.textContent.includes('завершён')`, 'кінця після «Завершить» у шторці', 8000);
  await wait(2000);

  console.log('3. Відхилити на телефоні');
  open(); await wait(3000); phone('3-phone-home');
  await wait(4000);
  await until(`!document.querySelector('.call')`, 'кінця минулого');
  await js(`document.querySelector('.chat-call:not(.is-voice)').click()`);
  await phoneSays(/phase INCOMING/, 'вхідного', 25000);
  await wait(1000); phone('3-phone-ring');
  tap('Отклонить');
  await until(`!document.querySelector('.call') || /Не может|завершён/.test(document.querySelector('.call-status')?.textContent)`, 'відмови', 12000);
  assert(!/FATAL EXCEPTION/.test(log()), 'застосунок упав');

  console.log('3б. Дзвонить інша Звонилка: спершу сам дзвінок, адреси — вже після «Ответить»');
  await until(`!document.querySelector('.call')`, 'кінця минулого');
  adb('logcat', '-c');
  await js(`(async () => {
    const { send, get } = await import('/js/api.js');
    const { seal } = await import('/js/seal.js');
    const { call } = await send('call', 'POST', { pre: true, audio: true });
    window.other = { id: call.id, go: async () => {
      const pc = window.other.pc = new RTCPeerConnection();
      const mic = await navigator.mediaDevices.getUserMedia({ audio: true });
      pc.createDataChannel('ctl'); pc.addTrack(mic.getTracks()[0], mic); pc.addTransceiver('video');
      await pc.setLocalDescription(await pc.createOffer());
      await new Promise((r) => { setTimeout(r, 2500); });
      await send('call/offer', 'POST', { id: call.id, offer: await seal(JSON.stringify(pc.localDescription)) });
      for (let i = 0; i < 60; i++) { const { call: now } = await get('call'); if (now.answer) { await pc.setRemoteDescription(JSON.parse(now.answer)); return; } await new Promise((r) => { setTimeout(r, 300); }); }
    } };
  })()`);
  await phoneSays(/phase INCOMING/, 'вхідного без адрес', 15000);
  tap('Ответить');
  await phoneSays(/phase CONNECTING/, 'відповіді', 10000);
  await js('void window.other.go()');
  await phoneSays(/phase LIVE/, 'розмови після адрес', 30000);
  await wait(3000);
  const far = await js(`(async () => { let n = 0; (await window.other.pc.getStats()).forEach((r) => { if (r.type === 'inbound-rtp' && r.kind === 'audio') n = r.packetsReceived; }); return n; })()`);
  console.log('   звук з телефона:', far);
  assert(far > 50, 'звук не дійшов');
  phone('3b-phone-live');
  tap('Завершить');
  await phoneSays(/phase ENDED/, 'кінця', 10000);
  await js('window.other.pc.close()');
  await wait(3000);
  assert(!/FATAL EXCEPTION/.test(log()), 'застосунок упав');

  console.log('4. Закрита звонилка: сповіщення й дзвінок через справжній push Google');
  let sub;
  for (let i = 0; i < 60 && !sub; i++) { if (i % 15 === 0) open(); await wait(2000); sub = sql.prepare("SELECT * FROM push WHERE side = 'vin'").get(); }
  assert(sub, 'телефон не підписався на сповіщення');
  console.log('   підписка', new URL(sub.endpoint).host, sub.dev);
  // Chrome «того самого телефона»: якби сервер послав і йому, Google відповів би 404 і рядок зник би
  sql.prepare('INSERT INTO push (endpoint, side, p256dh, auth, created, dev) VALUES (?, ?, ?, ?, ?, ?)').run('https://fcm.googleapis.com/fcm/send/nobody', 'vin', sub.p256dh, sub.auth, 1, sub.dev.replace(/^app/, 'Android 11.0.0'));
  adb('shell', 'input', 'keyevent', 'HOME'); await wait(3000); adb('shell', 'am', 'kill', APP); adb('logcat', '-c');
  const t = await (await fetch('http://127.0.0.1:8787/api/push-test', { method: 'POST', headers: { authorization: `Bearer ${KEY_VIN}`, 'content-type': 'application/json' }, body: JSON.stringify({ endpoint: sub.endpoint }) })).json();
  console.log('   Google відповів', t.status);
  await phoneSays(/push got test/, 'сповіщення', 60000);
  await wait(1500); adb('shell', 'cmd', 'statusbar', 'expand-notifications'); await wait(2000); phone('4-phone-note'); adb('shell', 'cmd', 'statusbar', 'collapse');
  console.log('   лист: звонилка підтверджує, прочитано на іншому пристрої — прибирає');
  const at = (path, key, body) => fetch(`http://127.0.0.1:8787/api/${path}`, { method: 'POST', headers: { authorization: `Bearer ${key}`, 'content-type': 'application/json' }, body: JSON.stringify(body) });
  adb('logcat', '-c');
  await at('letters', KEY_VONA, { kind: 'now', text: 'перевірка' });
  await phoneSays(/push got letter/, 'сповіщення про лист', 60000);
  await wait(1000);
  assert(/tag=radovalka-group/.test(adb('shell', 'dumpsys', 'notification').toString()), 'лист не в групі «Радовалка»');
  for (let i = 0; i < 20 && sql.prepare("SELECT by FROM notes WHERE tag = 'letter'").get()?.by !== 'app'; i++) await wait(500);
  assert.equal(sql.prepare("SELECT by FROM notes WHERE tag = 'letter'").get()?.by, 'app', 'звонилка не підтвердила сповіщення');
  await at('push-seen', KEY_VIN, {});
  await phoneSays(/push clear 1/, 'прибирання сповіщення', 60000);
  // Лист ліг у групу «Радовалка»; прочитали єдиний рядок — шапка групи теж зникла
  await wait(1000);
  assert(!/tag=radovalka-group/.test(adb('shell', 'dumpsys', 'notification').toString()), 'шапка групи лишилась без рядків');
  adb('shell', 'am', 'kill', APP);
  await until(`!document.querySelector('.call')`, 'кінця минулого');
  adb('shell', 'input', 'keyevent', 'SLEEP');
  await wait(2000);
  await js(`document.querySelector('.chat-call:not(.is-voice)').click()`);
  await phoneSays(/push got call/, 'push про дзвінок', 30000);
  await phoneSays(/phase INCOMING/, 'вхідного на весь екран', 20000);
  await wait(1500); phone('4-phone-ring');
  tap('Отклонить');
  await until(`!document.querySelector('.call') || /Не может|завершён/.test(document.querySelector('.call-status')?.textContent)`, 'відмови', 12000);
  assert(sql.prepare('SELECT 1 FROM push WHERE endpoint LIKE ?').get('%nobody'), 'сервер продублював сповіщення в Chrome');
  // Екран увімкнений, інший застосунок: дзвінок спливає зверху з кнопками
  await wait(3000); adb('shell', 'input', 'keyevent', 'WAKEUP'); adb('shell', 'wm', 'dismiss-keyguard'); adb('shell', 'input', 'keyevent', 'HOME'); await wait(2000); adb('shell', 'am', 'kill', APP); adb('logcat', '-c');
  await until(`!document.querySelector('.call')`, 'кінця минулого');
  await js(`document.querySelector('.chat-call.is-voice').click()`);
  await phoneSays(/push got call/, 'push про дзвінок', 30000);
  await wait(2000); phone('4-phone-headsup');
  assert(/ring_marimba/.test(adb('shell', 'dumpsys', 'notification').toString()), 'дзвінок не мелодією з Радовалки');
  await js(`document.querySelector('.call-end').click()`);
  await wait(5000); adb('shell', 'cmd', 'statusbar', 'expand-notifications'); await wait(1500); phone('4-phone-missed');
  assert(!/FATAL EXCEPTION/.test(log()), 'застосунок упав');

  console.log('5. «Место»: звонилка шле місце у фоні, у Радовалці — картка з картою');
  adb('shell', 'cmd', 'statusbar', 'collapse');
  adb('shell', 'cmd', 'location', 'set-location-enabled', 'true');
  // Як справжній GPS: точка приходить знову й знову, а не раз (служба питає раз на хвилину)
  const geo = (lat, lon) => adb('emu', 'geo', 'fix', String(lon), String(lat));
  const api = (path, key, method, body) => fetch(`http://127.0.0.1:8787/api/${path}`, { method, headers: { authorization: `Bearer ${key}`, 'content-type': 'application/json' }, body: body && JSON.stringify(body) });
  const placeDoc = () => JSON.parse(sql.prepare("SELECT v FROM docs WHERE k = 'place:vin'").get()?.v || 'null');
  const aes = await crypto.subtle.importKey('raw', Buffer.from(SECRET, 'base64url'), 'AES-GCM', false, ['decrypt']);
  const unseal = async (s) => { const raw = Buffer.from(s.slice(3), 'base64url'); return JSON.parse(new TextDecoder().decode(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: raw.subarray(0, 12) }, aes, raw.subarray(12)))); };
  const sharePlace = async () => {
    const { place } = await (await api('place', KEY_VIN, 'POST', { mins: 15, dev: 'e2ezvonilka' })).json();
    adb('logcat', '-c');
    adb('shell', 'am', 'start', '-a', 'android.intent.action.VIEW', '-c', 'android.intent.category.BROWSABLE', '-d', 'raduvalka-call://go', '-p', APP, '--es', 'key', `${KEY_VIN}.${SECRET}`, '--es', 'api', 'http://10.0.2.2:8787', '--es', 'place', String(place.started), '--es', 'until', String(place.until));
    return place;
  };
  const point = async (lat, lon, what, ms = 150000) => {
    const t = Date.now();
    while (Date.now() - t < ms) {
      geo(lat, lon);
      await wait(5000);
      const d = placeDoc();
      if (d?.loc?.startsWith('e1.') && d.by === 'dialer') { const p = await unseal(d.loc); if (Math.abs(p.lat - lat) < 1e-4 && Math.abs(p.lon - lon) < 1e-4) return p; }
    }
    throw new Error(`місце: не дочекались ${what} (${JSON.stringify(placeDoc())?.slice(0, 200)})`);
  };
  // «На карте» у неї — та сама точка (з точністю GPS емулятора, він дає 50.450098 замість 50.4501)
  const cardAt = (lat, lon) => `(() => { const a = document.querySelector('.place-card:not(.is-mine) .place-map'); if (!a) return false;
    const [y, x] = (new URL(a.href).searchParams.get('q') || '').split(',').map(Number); return Math.abs(y - ${lat}) < 1e-4 && Math.abs(x - ${lon}) < 1e-4; })()`;
  // Пристрій «відключили»: старий токен мертвий — звонилка мусить піти ключем і зареєструватись знову тим самим записом
  sql.prepare("UPDATE devices SET th = ? WHERE side = 'vin' AND name = 'Android · Звонилка'").run('0'.repeat(64));
  const tokenBefore = phoneAuth.token;
  geo(50.4501, 30.5234);
  await sharePlace();
  await phoneSays(/place start/, 'служби місця', 20000);
  const p1 = await point(50.4501, 30.5234, 'першої точки');
  console.log('   точка', JSON.stringify(p1));
  assert(!JSON.stringify(placeDoc()).includes('50.45'), 'на сервері відкриті координати');
  assert(/Делюсь местом до/.test(adb('shell', 'dumpsys', 'notification', '--noredact').toString()), 'нема сповіщення «Делюсь местом»');
  await until(cardAt(50.4501, 30.5234), 'картки «Он делится местом»', 30000);
  await shot('5-web-place');
  for (let i = 0; i < 40 && dialers()[0]?.th === '0'.repeat(64); i++) await wait(500);
  console.log('   після відключення:', dialers().length, 'запис(и), токен', dialers()[0]?.th === '0'.repeat(64) ? 'старий' : 'новий');
  assert(dialers().length === 1 && dialers()[0].th !== '0'.repeat(64), 'звонилка не зареєструвалась знову тим самим записом');
  adb('shell', 'cmd', 'statusbar', 'expand-notifications'); await wait(1500); phone('5-phone-place'); adb('shell', 'cmd', 'statusbar', 'collapse');
  await point(50.455, 30.53, 'нової точки після зсуву');
  await until(cardAt(50.455, 30.53), 'нової точки на картці', 30000);
  assert(phoneAuth.token > tokenBefore, 'після нової реєстрації звонилка не повернулась на токен');
  // «Перестать делиться местом» у самій Звонилці: сервер знає, сповіщення зникло
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`); await wait(2500); phone('5-phone-idle');
  tap('Перестать делиться местом');
  await phoneSays(/place stopped by me/, 'зупинки зі Звонилки', 15000);
  assert(placeDoc()?.stopped && !placeDoc().loc, 'сервер не знає про зупинку');
  await until(`!document.querySelector('.place-card')`, 'зникнення картки', 30000);
  assert(!/Делюсь местом до/.test(adb('shell', 'dumpsys', 'notification', '--noredact').toString()), 'сповіщення лишилось');
  // Зупинили в Радовалці (DELETE) — служба дізнається сама й гасне
  await sharePlace();
  await point(50.4501, 30.5234, 'точки другої роздачі');
  await api('place', KEY_VIN, 'DELETE');
  await phoneSays(/place stopped elsewhere|place stop 409/, 'зупинки з Радовалки', 100000);
  await wait(1500);
  assert(!/Делюсь местом до/.test(adb('shell', 'dumpsys', 'notification', '--noredact').toString()), 'сповіщення лишилось після зупинки з Радовалки');
  assert(!/FATAL EXCEPTION/.test(log()), 'застосунок упав');
  adb('shell', 'input', 'keyevent', 'HOME');

  console.log('5б. Ключ із посилання — лише привязка: Радовалка й звонилка ходять токенами, дзвінок доходить');
  env.LINK_ONLY = '1';
  const keyBefore = phoneAuth.key;
  phoneAuth.denied = 0;
  await cmd('Page.reload');
  await wait(6000);
  await js(`document.querySelectorAll('.welcome, .update-pill, .tour, .cookie-layer, .push-ask').forEach((e) => e.remove())`);
  await until(`!document.body.classList.contains('is-booting') && !!document.querySelector('.chat-call.is-voice')`, 'старту Радовалки токеном', 20000);
  assert(sql.prepare('SELECT COUNT(*) n FROM devices WHERE side = ?').get('vona').n >= 1, 'Радовалка в Chrome не пристрій');
  // Як у сценарії 4: екран погашено — вхідний на весь екран (з увімкненим він лише спливає зверху)
  adb('shell', 'am', 'kill', APP); adb('logcat', '-c');
  await until(`!document.querySelector('.call')`, 'кінця минулого');
  adb('shell', 'input', 'keyevent', 'SLEEP');
  await wait(2000);
  await js(`document.querySelector('.chat-call.is-voice').click()`);
  await phoneSays(/push got call/, 'push про дзвінок при LINK_ONLY', 30000);
  await phoneSays(/phase INCOMING/, 'вхідного при LINK_ONLY', 20000);
  await wait(1000); phone('5b-phone-ring');
  tap('Отклонить');
  await until(`!document.querySelector('.call') || /Не может|завершён/.test(document.querySelector('.call-status')?.textContent)`, 'відмови при LINK_ONLY', 12000);
  console.log('   телефон: відмов', phoneAuth.denied, 'ключем', phoneAuth.key - keyBefore);
  assert(phoneAuth.denied === 0 && phoneAuth.key === keyBefore, 'звонилка при LINK_ONLY ходила ключем або отримала 403');
  env.LINK_ONLY = '';
  adb('shell', 'input', 'keyevent', 'WAKEUP'); adb('shell', 'wm', 'dismiss-keyguard'); adb('shell', 'input', 'keyevent', 'HOME');

  console.log('5в. Звонилка без токена (як у неї до оновлення), LINK_ONLY: дзвінок при закритій — сама стає пристроєм і дзвінок доходить');
  // Застрягти на ключі з секретом: запис стерто, маршрут пристроїв вимкнено — старий токен мертвий, новий не отримати
  env.DEVICES = '';
  sql.prepare("DELETE FROM devices WHERE side = 'vin' AND name = 'Android · Звонилка'").run();
  open();
  await phoneSays(/device enrol http 404/, 'спроби реєстрації без маршруту пристроїв', 30000);
  await wait(1500);
  assert(dialers().length === 0, 'звонилка стала пристроєм без маршруту');
  adb('shell', 'input', 'keyevent', 'HOME');
  env.DEVICES = '1';
  env.LINK_ONLY = '1';
  phoneAuth.denied = 0;
  adb('shell', 'am', 'kill', APP); adb('logcat', '-c');
  await until(`!document.querySelector('.call')`, 'кінця минулого');
  adb('shell', 'input', 'keyevent', 'SLEEP');
  await wait(2000);
  await js(`document.querySelector('.chat-call.is-voice').click()`);
  await phoneSays(/push got call/, 'push про дзвінок (5в)', 30000);
  let rang = true;
  await phoneSays(/phase INCOMING/, 'вхідного без токена при LINK_ONLY', 25000).catch((e) => { rang = false; console.log('  ', e.message); });
  await wait(1000); phone('5c-phone-ring');
  if (rang) tap('Отклонить');
  await until(`!document.querySelector('.call') || /Не может|завершён|не ответил/i.test(document.querySelector('.call-status')?.textContent)`, 'кінця дзвінка (5в)', 40000).catch(() => js(`document.querySelector('.call-end, .call-hang')?.click()`));
  console.log('   вхідний:', rang, 'пристрій:', JSON.stringify(dialers().map((d) => d.state)), 'відмов 403:', phoneAuth.denied);
  assert(rang, 'звонилка без токена при LINK_ONLY не показала вхідний');
  assert(dialers().length === 1 && dialers()[0].state === 'ok', 'звонилка не стала пристроєм при LINK_ONLY');
  adb('shell', 'input', 'keyevent', 'WAKEUP'); adb('shell', 'wm', 'dismiss-keyguard'); adb('shell', 'input', 'keyevent', 'HOME');

  console.log('5г. Радовалка телефона дає Звонилці токен (крок 5): Звонилка бере його, свій запис прибирає, дзвінок доходить');
  // Так, як зробить Радовалка: вона — пристрій vin зі своїм токеном, ним заводить окремий запис Звонилці (свій pub)
  const b64 = (n) => Buffer.from(crypto.getRandomValues(new Uint8Array(n))).toString('base64url');
  const somePub = () => Buffer.concat([Buffer.from([4]), Buffer.from(crypto.getRandomValues(new Uint8Array(64)))]).toString('base64url');
  const sha = async (t) => Buffer.from(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(t))).toString('hex');
  const radTok = `dev-${b64(32)}`;
  const zvTok = `dev-${b64(32)}`;
  assert((await api('devices', KEY_VIN, 'POST', { pub: somePub(), th: await sha(radTok), have: true, proof, name: 'Android · Chrome' })).ok, 'Радовалка vin не стала пристроєм');
  assert((await api('devices', radTok, 'POST', { pub: somePub(), th: await sha(zvTok), have: true, proof, name: 'Android · Звонилка' })).ok, 'Радовалка не завела запис Звонилці');
  assert(dialers().length === 2, 'має бути два записи Звонилки: її власний і від Радовалки');
  // Крок 5: далі по секрету без токена не підключитись — Звонилка живе лише токеном від Радовалки
  env.SECRET_ENROL = '';
  const strict = await api('devices', KEY_VIN, 'POST', { pub: somePub(), th: await sha(`dev-${b64(32)}`), have: true, proof, name: 'Android · Звонилка' });
  const strictErr = (await strict.json().catch(() => ({}))).error;
  console.log('   ключ+секрет без токена:', strict.status, strictErr);
  assert(strict.status === 403 && strictErr === 'need-device', 'крок 5: ключ+секрет без токена мав отримати 403 need-device');
  open(null, '0', ['--es', 'tok', zvTok]);
  await phoneSays(/device token from Radovalka/, 'що Звонилка взяла токен від Радовалки', 20000);
  await phoneSays(/old device row dropped/, 'що Звонилка прибрала свій старий запис', 20000);
  const zvTh = await sha(zvTok);
  console.log('   записи Звонилки:', dialers().length, 'той, що від Радовалки:', dialers()[0]?.th === zvTh);
  assert(dialers().length === 1 && dialers()[0].th === zvTh, 'лишився не той запис Звонилки або два');
  // Радовалка кладе той самий S.tok у кожен намір — повторний не має прибирати її ж запис
  open(null, '0', ['--es', 'tok', zvTok]);
  await wait(6000);
  console.log('   вдруге той самий токен: записи', dialers().length, 'прибирала знову:', /old device row dropped/.test(log()));
  assert(dialers().length === 1 && dialers()[0].th === zvTh && !/device token from Radovalka|old device row dropped/.test(log()), 'повторний S.tok зламав запис Звонилки');
  adb('shell', 'input', 'keyevent', 'HOME');
  phoneAuth.denied = 0;
  phoneAuth.seen.clear();
  adb('shell', 'am', 'kill', APP); adb('logcat', '-c');
  await until(`!document.querySelector('.call')`, 'кінця минулого');
  adb('shell', 'input', 'keyevent', 'SLEEP');
  await wait(2000);
  await js(`document.querySelector('.chat-call.is-voice').click()`);
  await phoneSays(/push got call/, 'push про дзвінок (5г)', 30000);
  await phoneSays(/phase INCOMING/, 'вхідного з токеном від Радовалки', 20000);
  await wait(1000); phone('5d-phone-ring');
  tap('Отклонить');
  await until(`!document.querySelector('.call') || /Не может|завершён/.test(document.querySelector('.call-status')?.textContent)`, 'відмови (5г)', 12000);
  console.log('   телефон ходив:', [...phoneAuth.seen].map((a) => (a === `Bearer ${zvTok}` ? 'токен від Радовалки' : a.startsWith('Bearer dev-') ? 'інший токен' : 'ключ')), 'відмов', phoneAuth.denied);
  assert(phoneAuth.seen.has(`Bearer ${zvTok}`) && phoneAuth.seen.size === 1 && phoneAuth.denied === 0, 'звонилка ходила не токеном від Радовалки');
  env.LINK_ONLY = '';
  env.SECRET_ENROL = '1';
  adb('shell', 'input', 'keyevent', 'WAKEUP'); adb('shell', 'wm', 'dismiss-keyguard'); adb('shell', 'input', 'keyevent', 'HOME');

  console.log('6. Звонилка оновлює себе без запитань');
  adb('shell', 'cmd', 'statusbar', 'collapse'); await wait(1000);
  // Цей дозвіл людина дає один раз, коли підтверджує перше оновлення
  adb('shell', 'appops', 'set', APP, 'REQUEST_INSTALL_PACKAGES', 'allow');
  const updated = () => /lastUpdateTime=(.*)/.exec(adb('shell', 'dumpsys', 'package', APP).toString())[1].trim();
  const was = updated();
  adb('shell', 'am', 'start', '-n', `${APP}/.MainActivity`, '--es', 'update', 'http://10.0.2.2:8787/app.apk'); await wait(1500); adb('shell', 'input', 'keyevent', 'HOME');
  for (let i = 0; i < 30 && updated() === was; i++) await wait(2000);
  phone('5-phone-update');
  assert(updated() !== was, 'не оновилась');
  console.log('   ', was, '→', updated());
  console.log('УСЕ ПРАЦЮЄ');
} catch (e) {
  failed = true;
  console.log('FAIL', e.message);
  try { phone('fail-phone'); await shot('fail-web'); } catch { /* як є */ }
} finally {
  console.log(log().split('\n').slice(-60).join('\n'));
  writeFileSync(`${OUT}/logcat.txt`, adb('logcat', '-d'));
  // Застосунок «не відповідав» — де саме стояв головний потік
  try { writeFileSync(`${OUT}/lastanr.txt`, adbRaw('shell', 'dumpsys', 'activity', 'lastanr')); } catch (e) { writeFileSync(`${OUT}/lastanr.txt`, `lastanr: ${e.message}\n`); }
  try { appendFileSync(`${OUT}/logcat-all.txt`, `\n===== кінець\n${adbRaw('logcat', '-d')}`); } catch { /* журнал не обов'язковий */ }
  try { writeFileSync(`${OUT}/anr.txt`, adbRaw('shell', 'dumpsys', 'dropbox', '--print', 'data_app_anr')); } catch (e) { writeFileSync(`${OUT}/anr.txt`, `dropbox: ${e.message}\n`); }
  // Сліди «не відповідає» лежать у /data/anr — читати їх можна лише з root (емулятор google_apis дає)
  try {
    adb('root'); adb('wait-for-device');
    writeFileSync(`${OUT}/anr-traces.txt`, adb('shell', 'sh', '-c', 'ls -l /data/anr; for f in /data/anr/anr_*; do echo "== $f"; head -c 200000 "$f"; done'));
  } catch (e) { writeFileSync(`${OUT}/anr-traces.txt`, `root: ${e.message}\n`); }
  chrome.kill();
  process.exit(failed ? 1 : 0);
}
