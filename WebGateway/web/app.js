// HRemote in a browser: the login form, then the other computer's screen on a
// canvas. Everything goes through one WebSocket to the gateway (bridge.rs
// lists the messages).
'use strict';

const vietnamese = (navigator.language || '').toLowerCase().startsWith('vi');
const TEXT = vietnamese ? {
  subtitle: 'Điều khiển máy tính chạy UltraViewer hoặc HRemote ngay trên trình duyệt.',
  code: 'Mã truy cập', partner: 'ID đối tác', password: 'Mật khẩu', remember: 'Nhớ mã truy cập trên máy này',
  connect: 'Kết nối', connecting: 'Đang kết nối…', keyboard: '⌨ Bàn phím', paste: 'Dán', fit: 'Vừa màn hình',
  fullscreen: 'Toàn màn hình', disconnect: 'Ngắt kết nối', sharp: 'Nét', fast: 'Nhanh',
  enter: 'Nhập ID và mật khẩu của máy cần điều khiển.',
  wrongCode: 'Mã truy cập không đúng.', blocked: 'Nhập sai mã quá nhiều lần. Thử lại sau vài phút.',
  replaced: 'Phiên này đã được mở ở nơi khác.', lost: 'Mất kết nối tới máy chủ.',
  unreachable: 'Không kết nối được tới máy chủ.', viewOnly: 'Máy kia chỉ cho xem, không cho điều khiển.',
  copied: 'Đã chép chữ từ máy kia.', copy: 'Chép', fromComputer: 'Máy kia vừa chép chữ.',
  clipboardEmpty: 'Không đọc được chữ đã chép trên máy này.',
  check: 'UltraViewer yêu cầu kiểm tra bảo mật cho máy chủ web này trước khi cho kết nối.',
  checkLink: 'Mở trang kiểm tra bảo mật', demo: 'Chế độ thử: màn hình mẫu, không cần ID và mật khẩu.',
} : {
  subtitle: 'Control a computer running UltraViewer or HRemote from your browser.',
  code: 'Access code', partner: 'Partner ID', password: 'Password', remember: 'Remember the access code on this device',
  connect: 'Connect', connecting: 'Connecting…', keyboard: '⌨ Keyboard', paste: 'Paste', fit: 'Fit screen',
  fullscreen: 'Full screen', disconnect: 'Disconnect', sharp: 'Sharp', fast: 'Fast',
  enter: 'Enter the ID and password of the computer to control.',
  wrongCode: 'The access code is wrong.', blocked: 'Too many wrong access codes. Try again in a few minutes.',
  replaced: 'This session was opened somewhere else.', lost: 'The connection to the server was lost.',
  unreachable: 'Could not reach the server.', viewOnly: 'The other computer allows viewing only.',
  copied: 'Copied text from the other computer.', copy: 'Copy', fromComputer: 'The other computer copied text.',
  clipboardEmpty: 'Could not read the text copied on this device.',
  check: 'UltraViewer asks for a security check for this web server before it allows connections.',
  checkLink: 'Open the security check page', demo: 'Demo mode: a test screen, no ID or password needed.',
};

const $ = (id) => document.getElementById(id);
document.documentElement.lang = vietnamese ? 'vi' : 'en';
for (const node of document.querySelectorAll('[data-t]')) node.textContent = TEXT[node.dataset.t];

const isMac = /Mac|iPhone|iPad/.test(navigator.platform || navigator.userAgent);
const canvas = $('screen');
const context = canvas.getContext('2d', { alpha: false });
const keys = $('keys');

let socket = null;
let connected = false;     // the screen is showing
let viewOnly = false;
let detail = 'sharp';
let lastError = '';
let leaving = false;     // the user asked to disconnect

// ---------------------------------------------------------------- login

try {
  $('code').value = localStorage.getItem('hremote.code') || '';
  $('partner').value = localStorage.getItem('hremote.partner') || '';
  $('remember').checked = !!$('code').value;
} catch (_) { /* private mode */ }

function showLogin(message) {
  connected = false;
  $('session').hidden = true;
  $('login').hidden = false;
  $('connect').disabled = false;
  $('message').textContent = message || '';
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
}

function send(message) {
  if (socket && socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(message));
}

$('form').addEventListener('submit', (event) => {
  event.preventDefault();
  if (socket) return;
  $('connect').disabled = true;
  $('check').hidden = true;
  $('message').textContent = TEXT.connecting;
  lastError = '';
  leaving = false;
  try {
    if ($('remember').checked) localStorage.setItem('hremote.code', $('code').value);
    else localStorage.removeItem('hremote.code');
    localStorage.setItem('hremote.partner', $('partner').value.trim());
  } catch (_) { /* private mode */ }

  const ws = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws');
  ws.binaryType = 'arraybuffer';
  socket = ws;
  let opened = false;
  ws.onopen = () => { opened = true; };
  ws.onmessage = (event) => {
    if (typeof event.data === 'string') handle(JSON.parse(event.data));
    else drawRect(event.data);
  };
  ws.onclose = () => {
    if (socket !== ws) return;
    socket = null;
    releaseAll();
    showLogin(lastError || (!opened ? TEXT.unreachable : connected && !leaving ? TEXT.lost : ''));
  };
});

function handle(message) {
  switch (message.t) {
    case 'hello':
      if (message.demo) $('message').textContent = TEXT.demo;
      else if (!$('partner').value.trim() || !$('password').value) {
        lastError = TEXT.enter;
        socket.close();
        return;
      }
      send({
        t: 'connect', code: $('code').value, id: $('partner').value, password: $('password').value,
        w: Math.round(screen.width * (window.devicePixelRatio || 1)),
        h: Math.round(screen.height * (window.devicePixelRatio || 1)),
        lang: vietnamese ? 'vi' : 'en',
      });
      break;
    case 'status':
      if (!connected) $('message').textContent = message.text;
      break;
    case 'screen':
      startScreen(message.w, message.h);
      break;
    case 'viewonly':
      viewOnly = !!message.on;
      if (viewOnly) toast(TEXT.viewOnly);
      break;
    case 'clipboard':
      receiveClipboard(message.text);
      break;
    case 'check':
      $('check-link').href = message.url;
      $('check').hidden = false;
      lastError = TEXT.check;
      break;
    case 'error':
      lastError = { code: TEXT.wrongCode, blocked: TEXT.blocked, replaced: TEXT.replaced }[message.code] || message.text;
      socket.close();
      break;
    case 'closed':
      if (!lastError) lastError = message.text;
      socket.close();
      break;
  }
}

// ---------------------------------------------------------------- screen

const view = { zoom: 1, panX: 0, panY: 0 };

function startScreen(width, height) {
  canvas.width = width;
  canvas.height = height;
  context.fillStyle = '#000';
  context.fillRect(0, 0, width, height);
  drawing = Promise.resolve();
  if (!connected) {
    connected = true;
    $('password').value = '';
    $('login').hidden = true;
    $('session').hidden = false;
    $('bar').classList.remove('open');
    $('keybar').hidden = true;
    cursorAt = null;
    setDetail(detail, false);
  }
  view.zoom = 1;
  layout();
}

/** The scale at which the whole screen fits the window. */
function fitScale() {
  const stage = $('stage');
  return Math.min(stage.clientWidth / canvas.width, stage.clientHeight / canvas.height) || 1;
}

/** Places the canvas: centred when it fits, else panned within its edges. */
function layout() {
  const stage = $('stage');
  const scale = fitScale() * view.zoom;
  const [w, h] = [canvas.width * scale, canvas.height * scale];
  const place = (size, room, pan) => size <= room ? (room - size) / 2 : Math.min(0, Math.max(room - size, pan));
  view.panX = place(w, stage.clientWidth, view.panX);
  view.panY = place(h, stage.clientHeight, view.panY);
  canvas.style.transform = `translate(${view.panX}px, ${view.panY}px) scale(${scale})`;
  placeCursor();
}
window.addEventListener('resize', layout);

// A phone's keyboard covers the bottom of the page without resizing it: keep
// the session, and the key bar at its bottom, inside what is still visible.
if (window.visualViewport) {
  const fitViewport = () => {
    const session = $('session');
    session.style.top = visualViewport.offsetTop + 'px';
    session.style.height = visualViewport.height + 'px';
    layout();
  };
  visualViewport.addEventListener('resize', fitViewport);
  visualViewport.addEventListener('scroll', fitViewport);
}

/** A point of the window as a pixel of the other computer's screen. */
function remotePoint(clientX, clientY) {
  const box = canvas.getBoundingClientRect();
  const x = (clientX - box.left) * canvas.width / box.width;
  const y = (clientY - box.top) * canvas.height / box.height;
  return {
    x: Math.max(0, Math.min(canvas.width - 1, Math.round(x))),
    y: Math.max(0, Math.min(canvas.height - 1, Math.round(y))),
  };
}

// Rectangles decode in parallel but are drawn in the order they arrived.
let drawing = Promise.resolve();
function drawRect(buffer) {
  const header = new DataView(buffer, 0, 9);
  if (header.getUint8(0) !== 1) return;
  const [x, y] = [header.getUint16(1, true), header.getUint16(3, true)];
  const blob = new Blob([new Uint8Array(buffer, 9)], { type: 'image/jpeg' });
  const image = createImageBitmap(blob);
  drawing = drawing.then(() => image).then((bitmap) => {
    context.drawImage(bitmap, x, y);
    bitmap.close();
  }).catch(() => {});
}

// ---------------------------------------------------------------- mouse

let pendingMove = null;
function queueMove(point) {
  if (!pendingMove) requestAnimationFrame(() => { send({ t: 'm', ...pendingMove }); pendingMove = null; });
  pendingMove = point;
}
function flushMove() {
  if (pendingMove) { send({ t: 'm', ...pendingMove }); pendingMove = null; }
}
function button(index, down, point) {
  pendingMove = null;
  send({ t: 'b', b: index, d: down, ...point });
}

const BUTTONS = { 0: 0, 2: 1, 1: 2 };  // DOM button to left, right, middle
canvas.addEventListener('pointerdown', (event) => {
  if (event.pointerType === 'touch') return;
  event.preventDefault();
  canvas.setPointerCapture(event.pointerId);
  if (event.button in BUTTONS) button(BUTTONS[event.button], true, remotePoint(event.clientX, event.clientY));
});
canvas.addEventListener('pointerup', (event) => {
  if (event.pointerType === 'touch') return;
  event.preventDefault();
  if (event.button in BUTTONS) button(BUTTONS[event.button], false, remotePoint(event.clientX, event.clientY));
});
canvas.addEventListener('pointermove', (event) => {
  if (event.pointerType === 'touch') return;
  queueMove(remotePoint(event.clientX, event.clientY));
});
canvas.addEventListener('contextmenu', (event) => event.preventDefault());
canvas.addEventListener('wheel', (event) => {
  event.preventDefault();
  flushMove();
  // One notch of a wheel is about 100 px, or 3 lines.
  const notches = event.deltaMode === 1 ? event.deltaY / 3 : event.deltaMode === 2 ? event.deltaY : event.deltaY / 100;
  send({ t: 'w', s: -notches });
}, { passive: false });

// ---------------------------------------------------------------- touch
// One finger is the mouse. A tap clicks where the finger came down. Pressing
// and holding, then letting go, is a right click; pressing and holding, then
// sliding, drags with the left button. A slide without holding first only
// moves the pointer, so a tap that slips cannot drag anything. Two fingers
// scroll, or pinch to zoom the picture.

const TAP_SLOP = 16;    // a fingertip rolls as it taps
const HELD_SLOP = 8;
const LONG_PRESS_MS = 450;
const touch = { mode: 'none', armed: false, start: null, last: null, timer: 0, distance: 0, centre: null, zoom: 1, pan: null };

function touchPoint(t) { return { x: t.clientX, y: t.clientY }; }
function span(a, b) { return Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY); }
function middle(a, b) { return { x: (a.clientX + b.clientX) / 2, y: (a.clientY + b.clientY) / 2 }; }

// A finger hides what it points at, so touch gets a drawn pointer.
let cursorAt = null;
function showCursor(point) {
  cursorAt = point;
  placeCursor();
}
function placeCursor() {
  const cursor = $('cursor');
  if (!cursorAt) { cursor.hidden = true; return; }
  const box = canvas.getBoundingClientRect();
  const stage = $('stage').getBoundingClientRect();
  cursor.hidden = false;
  cursor.style.left = (box.left - stage.left + cursorAt.x * box.width / canvas.width) + 'px';
  cursor.style.top = (box.top - stage.top + cursorAt.y * box.height / canvas.height) + 'px';
}

function touchMoveTo(clientPoint, queued) {
  const point = remotePoint(clientPoint.x, clientPoint.y);
  showCursor(point);
  if (queued) queueMove(point); else send({ t: 'm', ...point });
  return point;
}

canvas.addEventListener('touchstart', (event) => {
  event.preventDefault();
  document.body.classList.add('touch');
  const fingers = event.touches;
  if (fingers.length === 1 && touch.mode === 'none') {
    touch.mode = 'pending';
    touch.armed = false;
    touch.start = touch.last = touchPoint(fingers[0]);
    touchMoveTo(touch.start, false);
    touch.timer = setTimeout(() => {
      if (touch.mode !== 'pending') return;
      touch.armed = true;
      if (navigator.vibrate) navigator.vibrate(15);
    }, LONG_PRESS_MS);
  } else if (fingers.length === 2) {
    clearTimeout(touch.timer);
    if (touch.mode === 'drag') button(0, false, remotePoint(touch.last.x, touch.last.y));
    touch.mode = 'two';
    touch.distance = span(fingers[0], fingers[1]);
    touch.centre = touch.last = middle(fingers[0], fingers[1]);
    touch.zoom = view.zoom;
    touch.pan = { x: view.panX, y: view.panY };
    touchMoveTo(touch.centre, false);
  }
}, { passive: false });

canvas.addEventListener('touchmove', (event) => {
  event.preventDefault();
  const fingers = event.touches;
  if (fingers.length === 1 && ['pending', 'hover', 'drag'].includes(touch.mode)) {
    const now = touchPoint(fingers[0]);
    if (touch.mode === 'pending') {
      const slop = touch.armed ? HELD_SLOP : TAP_SLOP;
      if (Math.hypot(now.x - touch.start.x, now.y - touch.start.y) < slop) return;
      clearTimeout(touch.timer);
      if (touch.armed) {
        touch.mode = 'drag';
        button(0, true, remotePoint(touch.start.x, touch.start.y));
      } else {
        touch.mode = 'hover';
      }
    }
    touch.last = now;
    touchMoveTo(now, true);
  } else if (fingers.length === 2 && ['two', 'zoom', 'scroll'].includes(touch.mode)) {
    const [distance, centre] = [span(fingers[0], fingers[1]), middle(fingers[0], fingers[1])];
    if (touch.mode === 'two') {
      if (Math.abs(distance / touch.distance - 1) > 0.12) touch.mode = 'zoom';
      else if (Math.hypot(centre.x - touch.centre.x, centre.y - touch.centre.y) > 12) touch.mode = 'scroll';
      else return;
    }
    if (touch.mode === 'zoom') {
      // The point of the picture under the fingers stays under them.
      const before = fitScale() * touch.zoom;
      view.zoom = Math.max(1, Math.min(8, touch.zoom * distance / touch.distance));
      const after = fitScale() * view.zoom;
      view.panX = centre.x - (touch.centre.x - touch.pan.x) * after / before;
      view.panY = centre.y - (touch.centre.y - touch.pan.y) * after / before;
      layout();
    } else {
      // Dragging down moves the content down, as a wheel turned up does.
      send({ t: 'w', s: (centre.y - touch.last.y) / 30 });
      touch.last = centre;
    }
  }
}, { passive: false });

function touchEnd(event) {
  event.preventDefault();
  if (event.touches.length > 0) {
    // A finger is still down after a two-finger gesture: wait for it to lift.
    if (!['pending', 'hover', 'drag'].includes(touch.mode)) touch.mode = 'done';
    return;
  }
  clearTimeout(touch.timer);
  if (touch.mode === 'pending' && event.type === 'touchend') {
    // Where the finger came down, not where it rolled to as it lifted.
    const point = remotePoint(touch.start.x, touch.start.y);
    const which = touch.armed ? 1 : 0;
    button(which, true, point);
    button(which, false, point);
  } else if (touch.mode === 'drag') {
    flushMove();
    button(0, false, remotePoint(touch.last.x, touch.last.y));
  } else if (touch.mode === 'hover') {
    flushMove();
  }
  touch.mode = 'none';
  touch.armed = false;
}
canvas.addEventListener('touchend', touchEnd, { passive: false });
canvas.addEventListener('touchcancel', touchEnd, { passive: false });

// ---------------------------------------------------------------- keyboard
// DOM `code` to [Windows virtual key, set-1 scan code, kind]. Kind 't' keys
// can carry the ASCII character they type, 'c' keys carry a control
// character, the rest are sent as the bare key (LinuxViewer's key_mapping).

const KEYS = {
  Minus: [0xbd, 0x0c, 't'], Equal: [0xbb, 0x0d, 't'], BracketLeft: [0xdb, 0x1a, 't'], BracketRight: [0xdd, 0x1b, 't'],
  Backslash: [0xdc, 0x2b, 't'], Semicolon: [0xba, 0x27, 't'], Quote: [0xde, 0x28, 't'], Backquote: [0xc0, 0x29, 't'],
  Comma: [0xbc, 0x33, 't'], Period: [0xbe, 0x34, 't'], Slash: [0xbf, 0x35, 't'], IntlBackslash: [0xe2, 0x56, 't'],
  Space: [0x20, 0x39, 't'],
  Enter: [0x0d, 0x1c, 'c', 13], Tab: [0x09, 0x0f, 'c', 9], Backspace: [0x08, 0x0e, 'c', 8], Escape: [0x1b, 0x01, 'c', 27],
  NumpadEnter: [0x0d, 0xe01c, 'c', 13],
  ShiftLeft: [0xa0, 0x2a], ShiftRight: [0xa1, 0x36], ControlLeft: [0xa2, 0x1d], ControlRight: [0xa3, 0xe01d],
  AltLeft: [0xa4, 0x38], AltRight: [0xa5, 0xe038], MetaLeft: [0x5b, 0xe05b], MetaRight: [0x5c, 0xe05c],
  ContextMenu: [0x5d, 0xe05d], CapsLock: [0x14, 0x3a], NumLock: [0x90, 0x45], ScrollLock: [0x91, 0x46],
  PrintScreen: [0x2c, 0xe037], Pause: [0x13, 0x45],
  Insert: [0x2d, 0xe052], Delete: [0x2e, 0xe053], Home: [0x24, 0xe047], End: [0x23, 0xe04f],
  PageUp: [0x21, 0xe049], PageDown: [0x22, 0xe051],
  ArrowLeft: [0x25, 0xe04b], ArrowRight: [0x27, 0xe04d], ArrowUp: [0x26, 0xe048], ArrowDown: [0x28, 0xe050],
  NumpadDecimal: [0x6e, 0x53, 't'], NumpadMultiply: [0x6a, 0x37, 't'], NumpadAdd: [0x6b, 0x4e, 't'],
  NumpadSubtract: [0x6d, 0x4a, 't'], NumpadDivide: [0x6f, 0xe035, 't'],
};
const LETTER_SCANS = [0x1e, 0x30, 0x2e, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32,
  0x31, 0x18, 0x19, 0x10, 0x13, 0x1f, 0x14, 0x16, 0x2f, 0x11, 0x2d, 0x15, 0x2c];
for (let i = 0; i < 26; i++) KEYS['Key' + String.fromCharCode(65 + i)] = [0x41 + i, LETTER_SCANS[i], 't'];
for (let i = 1; i <= 9; i++) KEYS['Digit' + i] = [0x30 + i, 0x01 + i, 't'];
KEYS.Digit0 = [0x30, 0x0b, 't'];
const FUNCTION_SCANS = [0x3b, 0x3c, 0x3d, 0x3e, 0x3f, 0x40, 0x41, 0x42, 0x43, 0x44, 0x57, 0x58];
for (let i = 0; i < 12; i++) KEYS['F' + (i + 1)] = [0x70 + i, FUNCTION_SCANS[i]];
const NUMPAD_SCANS = [0x52, 0x4f, 0x50, 0x51, 0x4b, 0x4c, 0x4d, 0x47, 0x48, 0x49];
for (let i = 0; i < 10; i++) KEYS['Numpad' + i] = [0x60 + i, NUMPAD_SCANS[i], 't'];

/** Keys that are down on the other computer, by DOM code. */
const held = new Map();
const isAlt = (code) => code === 'AltLeft' || code === 'AltRight';
const isModifier = (code) => /^(Shift|Control|Alt|Meta)(Left|Right)$/.test(code);

/** On a Mac keyboard Command does what Control does on Windows. */
function keyCode(event) {
  if (isMac && event.code === 'MetaLeft') return 'ControlLeft';
  if (isMac && event.code === 'MetaRight') return 'ControlRight';
  return event.code;
}

function sendKey(code, down, ch, system) {
  const [vk, scan] = KEYS[code];
  send({ t: 'k', vk, scan, ch, d: down, sys: system });
}

function press(code, ch) {
  const system = isAlt(code) || [...held.keys()].some(isAlt);
  held.set(code, { ch, system });
  sendKey(code, true, ch, system);
}

function release(code) {
  const key = held.get(code);
  if (!key) return;
  held.delete(code);
  sendKey(code, false, key.ch, key.system);
}

function releaseAll() {
  for (const code of [...held.keys()].reverse()) release(code);
}

// The key bar: the keys a phone's keyboard lacks. Ctrl, Alt, Shift and Win
// wait for the next key, from the bar or typed, so Ctrl then C is Ctrl+C. A
// second tap takes a modifier back; a long press keeps it on.
const BAR_KEYS = [['Esc', 'Escape'], ['Tab', 'Tab'], ['Ctrl', 'ControlLeft'], ['Alt', 'AltLeft'], ['Shift', 'ShiftLeft'],
  ['Win', 'MetaLeft'], ['←', 'ArrowLeft'], ['↓', 'ArrowDown'], ['↑', 'ArrowUp'], ['→', 'ArrowRight'], ['Del', 'Delete'],
  ['Home', 'Home'], ['End', 'End'], ['PgUp', 'PageUp'], ['PgDn', 'PageDown'],
  ...Array.from({ length: 12 }, (_, i) => ['F' + (i + 1), 'F' + (i + 1)])];
const armed = new Set();
const locked = new Set();

function showModifiers() {
  for (const node of document.querySelectorAll('#keybar button[data-modifier]')) {
    node.classList.toggle('armed', armed.has(node.dataset.modifier));
    node.classList.toggle('locked', locked.has(node.dataset.modifier));
  }
}

/** Presses a key with the waiting modifiers held around it, then lets go of those not locked. */
function chord(code) {
  if (!connected || viewOnly) return;
  const modifiers = [...armed];
  const shortcut = modifiers.some((m) => m !== 'ShiftLeft');
  const system = modifiers.some(isAlt);
  for (const m of modifiers) sendKey(m, true, 0, isAlt(m));
  const ch = !shortcut && KEYS[code][2] === 'c' ? KEYS[code][3] : 0;
  sendKey(code, true, ch, system);
  sendKey(code, false, ch, system);
  for (const m of modifiers.reverse()) sendKey(m, false, 0, isAlt(m));
  for (const m of modifiers) if (!locked.has(m)) armed.delete(m);
  showModifiers();
}

/** The key that types an ASCII character on a US keyboard, whatever Shift does to it. */
function codeTyping(character) {
  const c = character.toLowerCase();
  if (c >= 'a' && c <= 'z') return 'Key' + c.toUpperCase();
  if (c >= '0' && c <= '9') return 'Digit' + c;
  return { ' ': 'Space', '-': 'Minus', '=': 'Equal', '[': 'BracketLeft', ']': 'BracketRight', '\\': 'Backslash',
    ';': 'Semicolon', "'": 'Quote', '`': 'Backquote', ',': 'Comma', '.': 'Period', '/': 'Slash' }[c];
}

for (const [label, code] of BAR_KEYS) {
  const node = document.createElement('button');
  node.type = 'button';
  node.textContent = label;
  // The bar must not take the keyboard away from the hidden field.
  node.addEventListener('mousedown', (event) => event.preventDefault());
  if (isModifier(code)) {
    node.dataset.modifier = code;
    let timer = 0;
    let kept = false;
    node.addEventListener('pointerdown', () => {
      kept = false;
      timer = setTimeout(() => { kept = true; armed.add(code); locked.add(code); showModifiers(); }, 500);
    });
    node.addEventListener('pointerleave', () => clearTimeout(timer));
    node.addEventListener('click', () => {
      clearTimeout(timer);
      if (kept) return;
      if (!armed.delete(code)) armed.add(code);
      locked.delete(code);
      showModifiers();
    });
  } else {
    node.addEventListener('click', () => chord(code));
  }
  $('keybar').appendChild(node);
}

document.addEventListener('keydown', (event) => {
  if (!connected) return;
  // Text from an input method or a phone's keyboard arrives through #keys.
  if (event.isComposing || event.keyCode === 229) return;
  const code = keyCode(event);
  const shortcut = event.ctrlKey || event.altKey || event.metaKey;
  // Ctrl+V (Cmd+V): let the browser raise `paste`, which sends the text first.
  if (code === 'KeyV' && (event.ctrlKey || event.metaKey) && !event.altKey) return;
  event.preventDefault();
  if (viewOnly) return;
  const mapping = KEYS[code];
  const typed = event.key && [...event.key].length === 1 ? event.key : '';
  if (!mapping) {
    if (typed && !shortcut) send({ t: 'text', s: typed });
    return;
  }
  let ch = 0;
  if (!shortcut) {
    if (mapping[2] === 'c') ch = mapping[3];
    else if (mapping[2] === 't' && typed) {
      const unit = typed.charCodeAt(0);
      // Characters outside ASCII (another layout) are typed as text instead.
      if (typed.length !== 1 || unit < 0x20 || unit > 0x7e) return send({ t: 'text', s: typed });
      ch = unit;
    }
  }
  press(code, ch);
  // While Command is held a Mac browser never reports other keys coming up.
  if (isMac && event.metaKey && !isModifier(code)) release(code);
});

document.addEventListener('keyup', (event) => {
  if (!connected) return;
  event.preventDefault();
  release(keyCode(event));
});
window.addEventListener('blur', releaseAll);

// The phone's keyboard types into #keys. It is kept full of filler so that
// Backspace always has something to delete; each change is sent as the
// difference from what was there before.
const FILLER = '_'.repeat(32);
let typedBefore = FILLER;
let composing = false;

function resetKeys() {
  keys.value = typedBefore = FILLER;
  keys.setSelectionRange(FILLER.length, FILLER.length);
}
resetKeys();

function tapKey(code, ch) {
  if (armed.size) return chord(code);
  sendKey(code, true, ch, false);
  sendKey(code, false, ch, false);
}

keys.addEventListener('compositionstart', () => { composing = true; });
keys.addEventListener('compositionend', () => { composing = false; syncKeys(); resetKeys(); });
keys.addEventListener('input', () => { syncKeys(); if (!composing) resetKeys(); });

function syncKeys() {
  const now = keys.value;
  let same = 0;
  while (same < now.length && same < typedBefore.length && now[same] === typedBefore[same]) same++;
  if (connected && !viewOnly) {
    for (const _ of typedBefore.slice(same)) tapKey('Backspace', 8);
    const added = now.slice(same);
    for (const part of added.split('\n').flatMap((line, i) => i ? ['\n', line] : [line])) {
      // With a modifier waiting, a typed character is that key's shortcut.
      const shortcut = armed.size && part.length === 1 ? codeTyping(part) : null;
      if (part === '\n') tapKey('Enter', 13);
      else if (shortcut) chord(shortcut);
      else if (part) send({ t: 'text', s: part });
    }
  }
  typedBefore = now;
}

$('keyboard').addEventListener('click', () => {
  // The button shows and hides the keyboard together with the key bar.
  const show = $('keybar').hidden;
  $('keybar').hidden = !show;
  if (show) { resetKeys(); keys.focus({ preventScroll: true }); } else { keys.blur(); }
  layout();
});

// ---------------------------------------------------------------- clipboard

/** Puts text on the other computer's clipboard and presses Ctrl+V there. */
function pasteText(text) {
  if (!connected || viewOnly) return;
  if (!text) return toast(TEXT.clipboardEmpty);
  send({ t: 'clip', s: text });
  // Let the computer take the clipboard before Ctrl+V reads it.
  setTimeout(() => {
    const controlHeld = held.has('ControlLeft') || held.has('ControlRight');
    if (!controlHeld) sendKey('ControlLeft', true, 0, false);
    sendKey('KeyV', true, 0, false);
    sendKey('KeyV', false, 0, false);
    if (!controlHeld) sendKey('ControlLeft', false, 0, false);
  }, 150);
}

document.addEventListener('paste', (event) => {
  if (!connected) return;
  event.preventDefault();
  pasteText((event.clipboardData || window.clipboardData).getData('text'));
});

$('paste').addEventListener('click', () => {
  if (!navigator.clipboard || !navigator.clipboard.readText) return toast(TEXT.clipboardEmpty);
  navigator.clipboard.readText().then(pasteText, () => toast(TEXT.clipboardEmpty));
});

function receiveClipboard(text) {
  if (!text) return;
  const write = () => navigator.clipboard.writeText(text).then(() => toast(TEXT.copied));
  // Browsers may only allow writing the clipboard from a click.
  const offer = () => toast(TEXT.fromComputer, TEXT.copy, () => write().catch(() => {}));
  if (navigator.clipboard && navigator.clipboard.writeText) write().catch(offer);
  else offer();
}

// ---------------------------------------------------------------- toolbar

let toastTimer = 0;
function toast(text, action, run) {
  $('toast-text').textContent = text;
  const actionButton = $('toast-action');
  actionButton.hidden = !action;
  actionButton.textContent = action || '';
  actionButton.onclick = action ? () => { $('toast').hidden = true; run(); } : null;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').hidden = true; }, action ? 12000 : 4000);
}

function setDetail(value, tell) {
  detail = value;
  // The button names what a click switches to.
  $('detail').textContent = detail === 'sharp' ? TEXT.fast : TEXT.sharp;
  if (tell) send({ t: 'detail', v: detail });
}

$('bar-toggle').addEventListener('click', () => $('bar').classList.toggle('open'));
$('detail').addEventListener('click', () => setDetail(detail === 'sharp' ? 'fast' : 'sharp', true));
$('fit').addEventListener('click', () => { view.zoom = 1; layout(); });
$('fullscreen').addEventListener('click', () => {
  if (document.fullscreenElement) document.exitFullscreen();
  else if ($('session').requestFullscreen) $('session').requestFullscreen().catch(() => {});
});
$('disconnect').addEventListener('click', () => {
  leaving = true;
  send({ t: 'bye' });
  if (socket) socket.close();
});
// The toolbar's own buttons must not take the keyboard away from the session.
for (const control of document.querySelectorAll('#bar button')) {
  if (control.id !== 'keyboard') control.addEventListener('mousedown', (event) => event.preventDefault());
}
