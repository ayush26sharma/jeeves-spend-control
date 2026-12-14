const rupeeFormatter = new Intl.NumberFormat('en-IN');
const wireListeners = new Set();
let lastWire = null;

function emitWire(exchange) {
  lastWire = exchange;
  for (const fn of wireListeners) {
    fn(exchange);
  }
}

export function onWire(fn) {
  wireListeners.add(fn);
  if (lastWire) {
    fn(lastWire);
  }
  return () => wireListeners.delete(fn);
}

async function parseBody(res) {
  const text = await res.text();
  if (!text) return null;
  try {
    return JSON.parse(text);
  } catch {
    return text;
  }
}

export async function api(method, path, body, opts = {}) {
  const t0 = performance.now();
  const init = { method, headers: {} };
  if (body !== undefined) {
    init.headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  const res = await fetch(`/api${path}`, init);
  const parsed = await parseBody(res);
  const ms = Math.round(performance.now() - t0);
  if (!opts.silent) {
    emitWire({
      method,
      path: `/api${path}`,
      status: res.status,
      ms,
      request: body ?? null,
      response: parsed,
    });
  }
  return { status: res.status, body: parsed, ms };
}

export async function receiver(method, path) {
  const res = await fetch(`/receiver${path}`, { method });
  const parsed = await parseBody(res);
  return { status: res.status, body: parsed };
}

export async function burst(params, onLine) {
  const qs = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null) {
      qs.set(k, String(v));
    }
  }
  const url = `/burst?${qs.toString()}`;
  const res = await fetch(url, { method: 'POST' });
  if (!res.ok) {
    const err = await parseBody(res);
    throw new Error(err?.error || `Burst failed with HTTP ${res.status}`);
  }
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let doneLine = null;
  let sampleSwipe = null;

  const processLine = (raw) => {
    const trimmed = raw.trim();
    if (!trimmed) return;
    const obj = JSON.parse(trimmed);
    if (obj.i !== undefined) {
      sampleSwipe = obj;
    }
    if (obj.done) {
      doneLine = obj;
    }
    if (onLine) onLine(obj);
  };

  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let nl;
    while ((nl = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, nl);
      buffer = buffer.slice(nl + 1);
      processLine(line);
    }
  }
  buffer += decoder.decode();
  if (buffer.trim()) {
    processLine(buffer);
  }

  if (sampleSwipe) {
    emitWire({
      method: 'POST',
      path: '/api/authorizations (via /burst)',
      status: sampleSwipe.status,
      ms: sampleSwipe.ms,
      request: {
        networkAuthId: sampleSwipe.networkAuthId,
        cardId: sampleSwipe.cardId,
        amountMinor: params.amount,
        merchantName: params.merchant ?? 'Demo Merchant',
        mcc: params.mcc ?? '5734',
      },
      response: sampleSwipe.body ?? { error: sampleSwipe.error },
    });
  }
  return doneLine;
}

export async function reset() {
  const res = await fetch('/reset', { method: 'POST' });
  if (res.status !== 204) {
    const err = await parseBody(res);
    throw new Error(err?.error || `Reset failed with HTTP ${res.status}`);
  }
}

export function rupees(minor) {
  const sign = minor < 0 ? '-' : '';
  const abs = Math.abs(Math.trunc(minor));
  const whole = Math.trunc(abs / 100);
  const paise = abs % 100;
  const formatted = rupeeFormatter.format(whole);
  return paise === 0
    ? `${sign}₹${formatted}`
    : `${sign}₹${formatted}.${String(paise).padStart(2, '0')}`;
}

export function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  if (attrs) {
    for (const [k, v] of Object.entries(attrs)) {
      if (v === undefined || v === null || v === false) continue;
      if (k === 'class' || k === 'className') {
        node.className = v;
      } else if (k === 'text') {
        node.textContent = String(v);
      } else if (k === 'html') {
        node.innerHTML = String(v);
      } else if (k === 'disabled') {
        node.disabled = Boolean(v);
      } else if (k === 'style' && typeof v === 'object') {
        Object.assign(node.style, v);
      } else if (k.startsWith('on') && typeof v === 'function') {
        node.addEventListener(k.slice(2).toLowerCase(), v);
      } else {
        node.setAttribute(k, String(v));
      }
    }
  }
  const append = (child) => {
    if (child === undefined || child === null || child === false) return;
    if (Array.isArray(child)) {
      child.forEach(append);
    } else if (child instanceof Node) {
      node.appendChild(child);
    } else {
      node.appendChild(document.createTextNode(String(child)));
    }
  };
  children.forEach(append);
  return node;
}
