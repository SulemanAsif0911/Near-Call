'use strict';
/* ============ NearCall UI: setup, chats, dialer, people, settings, call screen ============ */
const $ = s => document.querySelector(s);
const esc = s => String(s == null ? '' : s).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const rnd = () => Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-4);

/* ---- native bridge (a harmless mock when previewed in a desktop browser) ---- */
const N = window.AndroidNative || {
  hasPerms: () => true, hasMic: () => true, requestPerms() { setTimeout(() => window.onPerms && onPerms(true), 100); },
  start: () => true, stop() {}, isRunning: () => true, snapshot() {}, drain: () => '[]',
  callState: () => '{"state":"idle"}', send() {}, call() {}, accept() {}, reject() {}, end() {},
  mute() {}, speaker() {}, setRelay() {}, batteryOk: () => true, batterySettings() {}, getInsets: () => '0,0,0,0'
};

/* ---- storage ---- */
const KEY = 'nc:v1';
const DEF = () => ({ me: null, lang: 'en', contacts: {}, chats: {}, unread: {}, calls: [], names: {}, relay: true });
let DB = Object.assign(DEF(), (() => { try { return JSON.parse(localStorage.getItem(KEY) || '{}'); } catch (e) { return {}; } })());
const save = () => { try { localStorage.setItem(KEY, JSON.stringify(DB)); } catch (e) {} };

const tr = (en, ur) => DB.lang === 'ur' ? ur : en;
function applyLang() { document.documentElement.lang = DB.lang; document.documentElement.dir = DB.lang === 'ur' ? 'rtl' : 'ltr'; }

/* ---- state ---- */
const ui = { tab: 'chats', chat: null, dial: '', call: null, callDir: '', mute: false, spk: false, perm: true, pendCall: null, tm: null };
let PEERS = [], NEAR = 0, RUN = false;

const nameOf = n => (DB.contacts[n] && DB.contacts[n].name) || DB.names[n] || n;
const initial = n => { const s = nameOf(n); return /^\d+$/.test(s) ? s.slice(-2) : (s.trim().charAt(0) || '?').toUpperCase(); };
function fmtT(ts) {
  const d = new Date(ts), n = new Date(), p = x => String(x).padStart(2, '0');
  return d.toDateString() === n.toDateString() ? p(d.getHours()) + ':' + p(d.getMinutes()) : p(d.getDate()) + '/' + p(d.getMonth() + 1);
}
const fmtDur = s => { s = Math.max(0, Math.round(s)); return String(Math.floor(s / 60)).padStart(2, '0') + ':' + String(s % 60).padStart(2, '0'); };
function toast(m) { const e = $('#toast'); e.textContent = m; e.classList.add('on'); clearTimeout(toast.t); toast.t = setTimeout(() => e.classList.remove('on'), 2600); }

/* ---- icons ---- */
const IC = {
  back: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M15 18l-6-6 6-6"/></svg>',
  phone: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M6.62 10.79c1.44 2.83 3.76 5.14 6.59 6.59l2.2-2.2c.27-.27.67-.36 1.02-.24 1.12.37 2.33.57 3.57.57.55 0 1 .45 1 1V20c0 .55-.45 1-1 1-9.39 0-17-7.61-17-17 0-.55.45-1 1-1h3.5c.55 0 1 .45 1 1 0 1.25.2 2.45.57 3.57.11.35.03.74-.25 1.02l-2.2 2.2z"/></svg>',
  chat: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M20 2H4a2 2 0 00-2 2v18l4-4h14a2 2 0 002-2V4a2 2 0 00-2-2z"/></svg>',
  dial: '<svg viewBox="0 0 24 24" fill="currentColor"><circle cx="6" cy="5" r="2"/><circle cx="12" cy="5" r="2"/><circle cx="18" cy="5" r="2"/><circle cx="6" cy="12" r="2"/><circle cx="12" cy="12" r="2"/><circle cx="18" cy="12" r="2"/><circle cx="6" cy="19" r="2"/><circle cx="12" cy="19" r="2"/><circle cx="18" cy="19" r="2"/></svg>',
  people: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M12 12a4 4 0 100-8 4 4 0 000 8zm0 2c-2.7 0-8 1.34-8 4v2h16v-2c0-2.66-5.3-4-8-4z"/></svg>',
  gear: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M19.43 12.98c.04-.32.07-.64.07-.98s-.03-.66-.07-.98l2.11-1.65c.19-.15.24-.42.12-.64l-2-3.46a.5.5 0 00-.61-.22l-2.49 1c-.52-.4-1.08-.73-1.69-.98l-.38-2.65A.49.49 0 0014 2h-4c-.25 0-.46.18-.49.42l-.38 2.65c-.61.25-1.17.59-1.69.98l-2.49-1a.5.5 0 00-.61.22l-2 3.46c-.13.22-.07.49.12.64l2.11 1.65c-.04.32-.07.65-.07.98s.03.66.07.98l-2.11 1.65c-.19.15-.24.42-.12.64l2 3.46c.12.22.39.3.61.22l2.49-1c.52.4 1.08.73 1.69.98l.38 2.65c.03.24.24.42.49.42h4c.25 0 .46-.18.49-.42l.38-2.65c.61-.25 1.17-.59 1.69-.98l2.49 1c.23.09.49 0 .61-.22l2-3.46c.12-.22.07-.49-.12-.64l-2.11-1.65zM12 15.5a3.5 3.5 0 110-7 3.5 3.5 0 010 7z"/></svg>',
  mic: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M12 14a3 3 0 003-3V5a3 3 0 00-6 0v6a3 3 0 003 3zm5-3a5 5 0 01-10 0H5a7 7 0 006 6.92V21h2v-3.08A7 7 0 0019 11h-2z"/></svg>',
  spk: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M3 9v6h4l5 5V4L7 9H3zm13.5 3a4.5 4.5 0 00-2.5-4.03v8.05A4.5 4.5 0 0016.5 12zM14 3.23v2.06a7 7 0 010 13.42v2.06a9 9 0 000-17.54z"/></svg>',
  bs: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 4H8l-7 8 7 8h13a2 2 0 002-2V6a2 2 0 00-2-2z"/><path d="M18 9l-6 6M12 9l6 6"/></svg>',
  send: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M2 21l21-9L2 3v7l15 2-15 2z"/></svg>',
  star: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M12 17.27L18.18 21l-1.64-7.03L22 9.24l-7.19-.61L12 2 9.19 8.63 2 9.24l5.46 4.73L5.82 21z"/></svg>',
  plus: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round"><path d="M12 5v14M5 12h14"/></svg>'
};

/* ---- data helpers ---- */
function addMsg(num, m) {
  const a = DB.chats[num] || (DB.chats[num] = []);
  a.push(m);
  if (a.length > 500) a.splice(0, a.length - 500);
}
const lastOf = n => { const a = DB.chats[n]; return a && a[a.length - 1]; };
const totalUnread = () => Object.values(DB.unread).reduce((a, b) => a + (b || 0), 0);
const peerFor = n => PEERS.find(p => p.num === n);
function hopTxt(p) { return p.near ? tr('Direct', 'براہ راست') : p.hp + ' ' + tr(p.hp === 1 ? 'hop' : 'hops', 'ہاپ'); }

/* ---- events coming from the native mesh ---- */
window.onMesh = function (ev) {
  if (!ev || !ev.k) return;
  if (ev.k === 'peers') {
    PEERS = ev.list || []; NEAR = ev.n || 0; RUN = true;
    PEERS.forEach(p => { if (p.name) DB.names[p.num] = p.name; });
    save();
    if (!ui.chat) render();
  } else if (ev.k === 'status') {
    RUN = !!ev.running; if (!RUN) { PEERS = []; NEAR = 0; }
    if (!ui.chat) render();
  } else if (ev.k === 'msg') {
    if (ev.name) DB.names[ev.from] = ev.name;
    addMsg(ev.from, { mid: ev.mid, me: false, t: ev.text, ts: ev.ts || Date.now() });
    if (ui.chat === ev.from) { updateMsgs(); } else { DB.unread[ev.from] = (DB.unread[ev.from] || 0) + 1; if (!ui.chat) render(); }
    save();
  } else if (ev.k === 'ack' || ev.k === 'relayed') {
    const st = ev.k === 'ack' ? 2 : 1;
    for (const n in DB.chats) for (const m of DB.chats[n]) if (m.me && m.mid === ev.mid && m.st < st) m.st = st;
    save();
    if (ui.chat) updateMsgs();
  } else if (ev.k === 'call') {
    handleCall(ev);
  } else if (ev.k === 'dup') {
    toast(tr('Another phone nearby uses your number. Pick a different one in Settings.', 'قریب کسی اور فون پر یہی نمبر ہے۔ سیٹنگز میں نیا نمبر چنیں۔'));
  }
};

window.onNativeResume = function () {
  try { JSON.parse(N.drain() || '[]').forEach(window.onMesh); } catch (e) {}
  try { N.snapshot(); } catch (e) {}
  try { const cs = JSON.parse(N.callState()); if (cs.state && cs.state !== 'idle') handleCall(cs); } catch (e) {}
  if (DB.me && !N.hasPerms()) { ui.perm = false; render(); }
};

window.onOpenPeer = function (num) { if (!DB.me) return; ui.chat = num; DB.unread[num] = 0; save(); render(); };

window.onPerms = function (ok) {
  if (ui.pendCall && N.hasMic()) { const n = ui.pendCall; ui.pendCall = null; placeCall(n); }
  if (N.hasPerms()) startNative();
  else { ui.perm = false; toast(tr('Bluetooth permissions are needed for the mesh to work', 'میش کے لیے بلوٹوتھ اجازتیں ضروری ہیں')); render(); }
};

window.onBack = function () {
  if ($('#sheet').classList.contains('on')) { closeSheet(); return true; }
  if (ui.call) return true;
  if (ui.chat) { ui.chat = null; render(); return true; }
  if (DB.me && ui.tab !== 'chats') { ui.tab = 'chats'; render(); return true; }
  return false;
};

function startNative() {
  if (!DB.me) return;
  if (!N.hasPerms()) { ui.perm = false; render(); return; }
  ui.perm = true;
  N.start(DB.me.num, DB.me.name);
  N.setRelay(!!DB.relay);
  setTimeout(() => { RUN = N.isRunning(); N.snapshot(); if (!ui.chat) render(); }, 900);
}

/* ---- calls ---- */
function placeCall(num) {
  if (!/^\d{3,15}$/.test(num)) { toast(tr('Enter a valid number', 'درست نمبر لکھیں')); return; }
  if (num === DB.me.num) { toast(tr('That is your own number', 'یہ آپ کا اپنا نمبر ہے')); return; }
  if (!N.hasPerms()) { N.requestPerms(); return; }
  if (!N.hasMic()) { ui.pendCall = num; N.requestPerms(); return; }
  if (!N.isRunning()) { toast(tr('Mesh is starting, try again', 'میش شروع ہو رہا ہے، دوبارہ کوشش کریں')); startNative(); return; }
  ui.callDir = 'out'; ui.mute = false; ui.spk = false;
  ui.call = { state: 'out', num, name: nameOf(num), since: 0 };
  N.call(num);
  renderCall();
}

function handleCall(ev) {
  if (ev.state === 'idle') {
    const c = ui.call;
    const num = ev.num || (c && c.num);
    if ((c || ev.reason === 'missed') && num) {
      const dir = ev.reason === 'missed' ? 'missed' : (ui.callDir || 'out');
      DB.calls.unshift({ num, dir, ts: Date.now(), dur: ev.dur || 0 });
      DB.calls.length = Math.min(DB.calls.length, 60);
      if (ev.name) DB.names[num] = ev.name;
      save();
    }
    if (c) {
      const R = { rejected: tr('Call declined', 'کال مسترد'), busy: tr('User is busy', 'صارف مصروف ہے'), noanswer: tr('No answer', 'جواب نہیں'),
        lost: tr('Connection lost', 'رابطہ ٹوٹ گیا'), nomic: tr('Microphone not available', 'مائیکروفون دستیاب نہیں') };
      if (R[ev.reason]) toast(R[ev.reason]);
    }
    ui.call = null; ui.mute = false; ui.spk = false;
    renderCall();
    if (!ui.chat) render();
    return;
  }
  if (ev.name) DB.names[ev.num] = ev.name;
  if (!ui.call || ui.call.num !== ev.num || ui.call.state !== ev.state) {
    if (ev.state === 'in') { ui.callDir = 'in'; ui.mute = false; ui.spk = false; }
    ui.call = { state: ev.state, num: ev.num, name: ev.name || nameOf(ev.num), since: ev.state === 'active' ? Date.now() : 0 };
    renderCall();
  }
}

function renderCall() {
  const o = $('#call'), c = ui.call;
  clearInterval(ui.tm);
  if (!c) { o.classList.remove('on'); o.innerHTML = ''; return; }
  o.classList.add('on');
  const st = c.state === 'out' ? tr('Calling…', 'کال ہو رہی ہے…')
    : c.state === 'in' ? tr('Incoming call', 'آنے والی کال')
    : '<span id="ctime">' + fmtDur((Date.now() - c.since) / 1000) + '</span>';
  let btns = '';
  if (c.state === 'in') {
    btns = '<button class="cb red hang" data-a="reject">' + IC.phone + '</button><button class="cb green" data-a="accept">' + IC.phone + '</button>';
  } else if (c.state === 'out') {
    btns = '<button class="cb red hang" data-a="endcall">' + IC.phone + '</button>';
  } else {
    btns = '<button class="cb' + (ui.mute ? ' on' : '') + '" data-a="mute">' + IC.mic + '</button>' +
      '<button class="cb red hang" data-a="endcall">' + IC.phone + '</button>' +
      '<button class="cb' + (ui.spk ? ' on' : '') + '" data-a="spk">' + IC.spk + '</button>';
  }
  o.innerHTML = '<div class="cav">' + esc(initial(c.num)) + '</div><h2>' + esc(nameOf(c.num)) + '</h2><p class="cnum">' + esc(c.num) +
    '</p><p class="cst">' + st + '</p><div class="cbtns">' + btns + '</div>';
  if (c.state === 'active') ui.tm = setInterval(() => { const e = $('#ctime'); if (e && ui.call) e.textContent = fmtDur((Date.now() - ui.call.since) / 1000); }, 1000);
}

/* ---- sheets ---- */
function openSheet(html) { const s = $('#sheet'); s.innerHTML = '<div class="in">' + html + '</div>'; s.classList.add('on'); }
function closeSheet() { const s = $('#sheet'); s.classList.remove('on'); s.innerHTML = ''; }

/* ---- screens ---- */
function topbar(title, sub, left, right) {
  $('#top').innerHTML = (left || '') + '<h1>' + esc(title) + (sub ? '<span class="sub">' + sub + '</span>' : '') + '</h1>' + (right || '');
}

function render() {
  applyLang();
  const main = $('#main'), foot = $('#foot');
  if (!DB.me) return renderSetup();
  if (ui.chat) return renderChat();
  const banner = !ui.perm
    ? '<div class="banner"><span class="grow">' + tr('Bluetooth permission is needed for nearby chat and calls.', 'قریبی چیٹ اور کال کے لیے بلوٹوتھ اجازت ضروری ہے۔') + '</span><button class="btn" data-a="perm">' + tr('Allow', 'اجازت دیں') + '</button></div>'
    : '';
  const status = RUN ? (NEAR > 0 ? NEAR + ' ' + tr('connected nearby', 'قریب منسلک') : tr('Searching for phones…', 'فون تلاش ہو رہے ہیں…')) : tr('Mesh is off', 'میش بند ہے');
  let html = '';
  if (ui.tab === 'chats') { topbar('NearCall', status); html = viewChats(); }
  else if (ui.tab === 'dial') { topbar(tr('Dial', 'ڈائل'), status); html = viewDial(); }
  else if (ui.tab === 'people') {
    topbar(tr('People', 'لوگ'), status, '', '<button class="ib" data-a="addc">' + IC.plus + '</button>');
    html = viewPeople();
  } else { topbar(tr('Settings', 'سیٹنگز'), status); html = viewSettings(); }
  main.innerHTML = '<div class="wrap">' + banner + html + '</div>';
  const un = totalUnread();
  const T = (id, ic, label) => '<button class="tab' + (ui.tab === id ? ' on' : '') + '" data-a="tab" data-v="' + id + '">' + ic + '<span>' + label + '</span>' +
    (id === 'chats' && un ? '<i class="dot">' + un + '</i>' : '') + '</button>';
  foot.innerHTML = '<nav class="tabs">' + T('chats', IC.chat, tr('Chats', 'چیٹس')) + T('dial', IC.dial, tr('Dial', 'ڈائل')) +
    T('people', IC.people, tr('People', 'لوگ')) + T('set', IC.gear, tr('Settings', 'سیٹنگز')) + '</nav>';
}

function renderSetup() {
  topbar('NearCall', tr('Offline chat & calls over Bluetooth', 'بلوٹوتھ پر آف لائن چیٹ اور کال'));
  $('#foot').innerHTML = '';
  $('#main').innerHTML = '<div class="wrap"><div class="card"><h3>' + tr('Create your number', 'اپنا نمبر بنائیں') + '</h3>' +
    '<p class="hint">' + tr('Pick any 11-digit number and your name. Friends nearby can call or message you on it. No SIM, no internet.', 'کوئی بھی 11 ہندسوں کا نمبر اور اپنا نام چنیں۔ قریبی دوست اسی پر کال یا میسج کر سکتے ہیں۔ نہ سم، نہ انٹرنیٹ۔') + '</p>' +
    '<label class="lbl">' + tr('Your name', 'آپ کا نام') + '</label><input class="inp" id="sName" maxlength="24" autocomplete="off">' +
    '<label class="lbl">' + tr('Your number (11 digits)', 'آپ کا نمبر (11 ہندسے)') + '</label>' +
    '<div style="display:flex;gap:8px"><input class="inp" id="sNum" inputmode="numeric" maxlength="11" value="' + genNum() + '" style="direction:ltr"><button class="btn ghost sm" data-a="gen">' + tr('Random', 'رینڈم') + '</button></div>' +
    '<button class="btn block" style="margin-top:16px" data-a="setup">' + tr('Start', 'شروع کریں') + '</button>' +
    '<button class="btn ghost block" style="margin-top:8px" data-a="lang">' + (DB.lang === 'ur' ? 'English' : 'اردو') + '</button></div>' +
    '<p class="hint">' + tr('Works only between phones within Bluetooth range. Every phone with the app also relays messages for others, so the network grows with more users.', 'صرف بلوٹوتھ رینج کے فونز کے درمیان کام کرتا ہے۔ ایپ والا ہر فون دوسروں کے پیغام آگے بھی بھیجتا ہے، اس لیے زیادہ صارفین سے نیٹ ورک بڑھتا ہے۔') + '</p></div>';
}
const genNum = () => '09' + String(Math.floor(Math.random() * 1e9)).padStart(9, '0');

function viewChats() {
  const nums = Object.keys(DB.chats).filter(n => DB.chats[n].length).sort((a, b) => lastOf(b).ts - lastOf(a).ts);
  if (!nums.length) return '<div class="empty">' + IC.chat + '<p>' + tr('No chats yet. Open People or Dial to start one.', 'ابھی کوئی چیٹ نہیں۔ شروع کرنے کے لیے لوگ یا ڈائل کھولیں۔') + '</p></div>';
  return '<div class="card">' + nums.map(n => {
    const m = lastOf(n), u = DB.unread[n] || 0;
    return '<div class="row" data-a="open" data-v="' + esc(n) + '"><div class="av">' + esc(initial(n)) + '</div><div class="grow"><div class="t1">' + esc(nameOf(n)) +
      '</div><div class="t2">' + (m.me ? '✓ ' : '') + esc(m.t) + '</div></div><div class="meta">' + fmtT(m.ts) + (u ? '<br><span class="badge">' + u + '</span>' : '') + '</div></div>';
  }).join('') + '</div>';
}

function viewDial() {
  const keys = ['1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '0', 'bs'];
  const rec = DB.calls.slice(0, 12).map(c => {
    const lab = c.dir === 'missed' ? tr('Missed', 'مس') : c.dir === 'in' ? tr('Incoming', 'آنے والی') : tr('Outgoing', 'جانے والی');
    return '<div class="row" data-a="fill" data-v="' + esc(c.num) + '"><div class="av ' + (c.dir === 'missed' ? '' : 'dim') + '">' + esc(initial(c.num)) + '</div><div class="grow"><div class="t1" style="' + (c.dir === 'missed' ? 'color:var(--bad)' : '') + '">' + esc(nameOf(c.num)) +
      '</div><div class="t2">' + lab + (c.dur ? ' · ' + fmtDur(c.dur) : '') + ' · ' + fmtT(c.ts) + '</div></div><button class="circ ghost" data-a="call" data-v="' + esc(c.num) + '">' + IC.phone + '</button></div>';
  }).join('');
  return '<div class="card"><div class="disp" id="disp">' + esc(ui.dial) + '</div><div class="dname" id="dname">' + dialName() + '</div>' +
    '<div class="pad">' + keys.map(k => '<button class="k" data-a="' + (k === 'bs' ? 'bs' : 'key') + '" data-v="' + k + '">' + (k === 'bs' ? IC.bs.replace('<svg', '<svg style="width:26px;height:26px"') : k) + '</button>').join('') + '</div>' +
    '<div class="dact"><button class="btn ok grow" data-a="dialcall">' + tr('Call', 'کال') + '</button><button class="btn ghost grow" data-a="dialmsg">' + tr('Message', 'پیغام') + '</button></div></div>' +
    (rec ? '<h2 class="sec">' + tr('Recent calls', 'حالیہ کالیں') + '</h2><div class="card">' + rec + '</div>' : '');
}
function dialName() {
  const n = ui.dial; if (!n) return '';
  const nm = (DB.contacts[n] && DB.contacts[n].name) || DB.names[n];
  const p = peerFor(n);
  return esc(nm || '') + (p ? ' · <b>' + tr('nearby', 'قریب') + '</b>' : '');
}
function updateDial() { const d = $('#disp'); if (d) { d.textContent = ui.dial; $('#dname').innerHTML = dialName(); } }

function viewPeople() {
  const near = PEERS.map(p => {
    const saved = !!DB.contacts[p.num];
    return '<div class="row" data-a="open" data-v="' + esc(p.num) + '"><div class="av">' + esc(initial(p.num)) + '</div><div class="grow"><div class="t1">' + esc(nameOf(p.num)) +
      '</div><div class="t2" style="direction:ltr;text-align:start">' + esc(p.num) + ' · <span class="chip ' + (p.near ? 'on' : '') + '">' + hopTxt(p) + '</span></div></div><div class="ra">' +
      (saved ? '' : '<button class="circ ghost" data-a="savep" data-v="' + esc(p.num) + '">' + IC.star + '</button>') +
      '<button class="circ" data-a="call" data-v="' + esc(p.num) + '">' + IC.phone + '</button></div></div>';
  }).join('');
  const saved = Object.values(DB.contacts).sort((a, b) => a.name.localeCompare(b.name)).map(c => {
    const on = !!peerFor(c.num);
    return '<div class="row" data-a="open" data-v="' + esc(c.num) + '"><div class="av ' + (on ? '' : 'dim') + '">' + esc(initial(c.num)) + '</div><div class="grow"><div class="t1">' + esc(c.name) +
      '</div><div class="t2" style="direction:ltr;text-align:start">' + esc(c.num) + ' · ' + (on ? tr('nearby', 'قریب') : tr('not seen now', 'ابھی نظر نہیں')) + '</div></div><div class="ra">' +
      '<button class="circ ghost" data-a="editc" data-v="' + esc(c.num) + '">' + IC.gear + '</button><button class="circ" data-a="call" data-v="' + esc(c.num) + '">' + IC.phone + '</button></div></div>';
  }).join('');
  return '<h2 class="sec">' + tr('Nearby now', 'اب قریب') + '</h2>' +
    (near ? '<div class="card">' + near + '</div>' : '<div class="card hint">' + tr('Nobody found yet. Ask a friend to open NearCall and stand close. Turn Bluetooth and location on.', 'ابھی کوئی نہیں ملا۔ دوست سے کہیں NearCall کھولے اور قریب آئے۔ بلوٹوتھ اور لوکیشن آن رکھیں۔') + '</div>') +
    '<h2 class="sec">' + tr('Saved contacts', 'محفوظ رابطے') + '</h2>' +
    (saved ? '<div class="card">' + saved + '</div>' : '<div class="card hint">' + tr('Tap + to save a name and number.', 'نام اور نمبر محفوظ کرنے کے لیے + دبائیں۔') + '</div>');
}

function viewSettings() {
  const bat = N.batteryOk();
  return '<div class="card"><h3>' + tr('My number', 'میرا نمبر') + '</h3><div class="t1" style="direction:ltr;text-align:start;font-size:20px">' + esc(DB.me.num) + '</div><div class="t2">' + esc(DB.me.name) + '</div>' +
    '<button class="btn ghost sm" style="margin-top:10px" data-a="editme">' + tr('Change', 'تبدیل کریں') + '</button></div>' +
    '<div class="card"><h3>' + tr('Mesh', 'میش') + '</h3>' +
    '<label class="sw"><span><b>' + tr('Help the network', 'نیٹ ورک کی مدد کریں') + '</b><br><span class="hint">' + tr('Relay messages and calls for others nearby. Uses a little battery.', 'قریبی لوگوں کے پیغام اور کالیں آگے بھیجیں۔ تھوڑی بیٹری لگتی ہے۔') + '</span></span><input type="checkbox" data-a="relay" ' + (DB.relay ? 'checked' : '') + '></label>' +
    '<p class="hint">' + (RUN ? tr('Running in the background.', 'پس منظر میں چل رہا ہے۔') : tr('Not running.', 'چل نہیں رہا۔')) + '</p>' +
    (RUN ? '<button class="btn ghost sm" data-a="stopsvc">' + tr('Turn off', 'بند کریں') + '</button>' : '<button class="btn sm" data-a="startsvc">' + tr('Turn on', 'چالو کریں') + '</button>') + '</div>' +
    '<div class="card"><h3>' + tr('Keep it alive in the background', 'پس منظر میں چلتا رکھیں') + '</h3><p class="hint">' + (bat ? tr('Battery optimisation is off for NearCall. Good.', 'NearCall کے لیے بیٹری آپٹیمائزیشن بند ہے۔ بہت خوب۔') : tr('Allow NearCall to run without battery limits so it can receive messages and calls with the screen off. On Xiaomi, Oppo, Vivo, Infinix and Tecno also enable Autostart.', 'اسکرین بند ہونے پر پیغام اور کال وصول کرنے کے لیے NearCall کو بیٹری کی حد کے بغیر چلنے دیں۔ شیاؤمی، اوپو، ویوو، انفنکس اور ٹیکنو پر آٹو اسٹارٹ بھی آن کریں۔')) + '</p>' +
    (bat ? '' : '<button class="btn sm" data-a="battery">' + tr('Open battery settings', 'بیٹری سیٹنگز کھولیں') + '</button>') + '</div>' +
    '<div class="card"><h3>' + tr('Language', 'زبان') + '</h3><button class="btn ghost sm" data-a="lang">' + (DB.lang === 'ur' ? 'English' : 'اردو') + '</button></div>' +
    '<p class="hint" style="padding:0 6px">' + tr('Range is about 10 m per hop (more in open space). Messages hop across phones that have the app. Not for emergencies.', 'ہر ہاپ کی رینج تقریباً 10 میٹر ہے (کھلی جگہ میں زیادہ)۔ پیغام ایپ والے فونز کے ذریعے آگے جاتے ہیں۔ ہنگامی حالات کے لیے نہیں۔') + '</p>';
}

/* ---- chat ---- */
function renderChat() {
  const n = ui.chat, p = peerFor(n);
  DB.unread[n] = 0; save();
  topbar(nameOf(n), esc(n) + ' · ' + (p ? hopTxt(p) : tr('not in range now', 'ابھی رینج میں نہیں')),
    '<button class="ib" data-a="back"><span class="flip">' + IC.back + '</span></button>',
    '<button class="ib" data-a="call" data-v="' + esc(n) + '">' + IC.phone + '</button>');
  $('#main').innerHTML = '<div class="wrap"><div id="msgs"></div></div>';
  $('#foot').innerHTML = '<div class="compose"><textarea id="cin" rows="1" placeholder="' + tr('Message', 'پیغام') + '"></textarea><button class="circ" data-a="send">' + IC.send + '</button></div>';
  const t = $('#cin');
  t.addEventListener('input', () => { t.style.height = 'auto'; t.style.height = Math.min(t.scrollHeight, 110) + 'px'; });
  updateMsgs(true);
}
function updateMsgs(force) {
  const box = $('#msgs'); if (!box || !ui.chat) return;
  const main = $('#main'), atBottom = force || main.scrollHeight - main.scrollTop - main.clientHeight < 80;
  const tick = m => m.st === 2 ? '✓✓' : m.st === 1 ? '✓' : '🕓';
  box.innerHTML = (DB.chats[ui.chat] || []).map(m =>
    '<div class="b ' + (m.me ? 'me' : 'them') + '">' + esc(m.t) + '<small>' + fmtT(m.ts) + (m.me ? ' ' + tick(m) : '') + '</small></div>').join('');
  if (atBottom) main.scrollTop = main.scrollHeight;
}
function sendMsg() {
  const t = $('#cin'); if (!t) return;
  const text = t.value.trim(); if (!text) return;
  t.value = ''; t.style.height = 'auto';
  const mid = rnd();
  addMsg(ui.chat, { mid, me: true, t: text, ts: Date.now(), st: 0 });
  save();
  if (!N.isRunning()) { toast(tr('Mesh is off. Message will wait.', 'میش بند ہے۔ پیغام انتظار کرے گا۔')); }
  N.send(ui.chat, mid, text);
  updateMsgs(true);
  t.focus();
}

/* ---- sheets: contacts / profile ---- */
function contactSheet(num) {
  const c = DB.contacts[num] || { name: DB.names[num] || '', num: num || '' };
  openSheet('<h3>' + (DB.contacts[num] ? tr('Edit contact', 'رابطہ تبدیل کریں') : tr('Save contact', 'رابطہ محفوظ کریں')) + '</h3>' +
    '<label class="lbl">' + tr('Name', 'نام') + '</label><input class="inp" id="cName" maxlength="24" value="' + esc(c.name) + '">' +
    '<label class="lbl">' + tr('Number', 'نمبر') + '</label><input class="inp" id="cNum" inputmode="numeric" maxlength="15" style="direction:ltr" value="' + esc(c.num) + '" ' + (DB.contacts[num] ? 'readonly' : '') + '>' +
    '<div style="display:flex;gap:8px;margin-top:16px"><button class="btn grow" data-a="savec">' + tr('Save', 'محفوظ') + '</button>' +
    (DB.contacts[num] ? '<button class="btn bad" data-a="delc" data-v="' + esc(num) + '">' + tr('Delete', 'حذف') + '</button>' : '') +
    '<button class="btn ghost" data-a="closesheet">' + tr('Cancel', 'منسوخ') + '</button></div>');
}
function meSheet() {
  openSheet('<h3>' + tr('My number', 'میرا نمبر') + '</h3>' +
    '<label class="lbl">' + tr('Name', 'نام') + '</label><input class="inp" id="mName" maxlength="24" value="' + esc(DB.me.name) + '">' +
    '<label class="lbl">' + tr('Number (11 digits)', 'نمبر (11 ہندسے)') + '</label><input class="inp" id="mNum" inputmode="numeric" maxlength="11" style="direction:ltr" value="' + esc(DB.me.num) + '">' +
    '<div style="display:flex;gap:8px;margin-top:16px"><button class="btn grow" data-a="saveme">' + tr('Save', 'محفوظ') + '</button><button class="btn ghost" data-a="closesheet">' + tr('Cancel', 'منسوخ') + '</button></div>');
}

/* ---- actions ---- */
document.addEventListener('click', e => {
  const el = e.target.closest('[data-a]'); if (!el || el.tagName === 'INPUT') return;
  act(el.dataset.a, el.dataset.v, el);
});
document.addEventListener('change', e => {
  const el = e.target;
  if (el.dataset && el.dataset.a === 'relay') { DB.relay = el.checked; save(); N.setRelay(DB.relay); }
});
document.addEventListener('keydown', e => {
  if (e.target && e.target.id === 'cin' && e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); sendMsg(); }
});

function act(a, v) {
  switch (a) {
    case 'tab': ui.tab = v; render(); break;
    case 'open': ui.chat = v; DB.unread[v] = 0; save(); render(); break;
    case 'back': ui.chat = null; render(); break;
    case 'key': if (ui.dial.length < 15) { ui.dial += v; updateDial(); } break;
    case 'bs': ui.dial = ui.dial.slice(0, -1); updateDial(); break;
    case 'fill': ui.dial = v; updateDial(); break;
    case 'dialcall': placeCall(ui.dial); break;
    case 'dialmsg': if (/^\d{3,15}$/.test(ui.dial)) { ui.chat = ui.dial; render(); } else toast(tr('Enter a valid number', 'درست نمبر لکھیں')); break;
    case 'call': placeCall(v); break;
    case 'send': sendMsg(); break;
    case 'accept': if (!N.hasMic()) { N.requestPerms(); } else N.accept(); break;
    case 'reject': N.reject(); break;
    case 'endcall': N.end(); break;
    case 'mute': ui.mute = !ui.mute; N.mute(ui.mute); renderCall(); break;
    case 'spk': ui.spk = !ui.spk; N.speaker(ui.spk); renderCall(); break;
    case 'addc': contactSheet(''); break;
    case 'editc': contactSheet(v); break;
    case 'savep': contactSheet(v); break;
    case 'savec': {
      const name = $('#cName').value.trim(), num = $('#cNum').value.trim();
      if (!name || !/^\d{3,15}$/.test(num)) { toast(tr('Enter a name and a valid number', 'نام اور درست نمبر لکھیں')); break; }
      DB.contacts[num] = { name, num }; save(); closeSheet(); render(); break;
    }
    case 'delc': delete DB.contacts[v]; save(); closeSheet(); render(); break;
    case 'closesheet': closeSheet(); break;
    case 'editme': meSheet(); break;
    case 'saveme': {
      const name = $('#mName').value.trim(), num = $('#mNum').value.trim();
      if (!name || !/^\d{11}$/.test(num)) { toast(tr('Name and an 11-digit number are required', 'نام اور 11 ہندسوں کا نمبر ضروری ہے')); break; }
      DB.me = { name, num }; save(); closeSheet(); startNative(); render(); break;
    }
    case 'lang': DB.lang = DB.lang === 'ur' ? 'en' : 'ur'; save(); render(); break;
    case 'gen': $('#sNum').value = genNum(); break;
    case 'setup': {
      const name = $('#sName').value.trim(), num = $('#sNum').value.trim();
      if (!name) { toast(tr('Enter your name', 'اپنا نام لکھیں')); break; }
      if (!/^\d{11}$/.test(num)) { toast(tr('Number must be exactly 11 digits', 'نمبر بالکل 11 ہندسوں کا ہونا چاہیے')); break; }
      DB.me = { name, num }; save(); ui.tab = 'chats'; render();
      if (N.hasPerms()) startNative(); else N.requestPerms();
      break;
    }
    case 'perm': N.requestPerms(); break;
    case 'battery': N.batterySettings(); break;
    case 'startsvc': startNative(); break;
    case 'stopsvc': N.stop(); RUN = false; PEERS = []; NEAR = 0; render(); break;
  }
}

/* ---- boot ---- */
applyLang();
render();
if (DB.me) {
  if (N.hasPerms()) startNative(); else { ui.perm = false; render(); }
  try { window.onNativeResume(); } catch (e) {}
}
