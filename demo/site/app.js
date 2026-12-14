import { api, receiver, reset, rupees, el, onWire } from './lib.js';
import { stages } from './stages.js';

const navList = document.getElementById('nav-list');
const stageRoot = document.getElementById('stage-root');
const bannerEl = document.getElementById('engine-banner');
const resetBtn = document.getElementById('reset-btn');
const toastEl = document.getElementById('reset-toast');

const sysTeamName = document.getElementById('sys-team-name');
const sysTeamNumbers = document.getElementById('sys-team-numbers');
const sysTeamGauge = document.getElementById('sys-team-gauge');
const sysOutboxCount = document.getElementById('sys-outbox-count');
const sysOutboxList = document.getElementById('sys-outbox-list');
const sysWebhookLine = document.getElementById('sys-webhook-line');
const sysWebhookSub = document.getElementById('sys-webhook-sub');

let currentIndex = 0;
let toastTimer = null;
let resetting = false;
let pollInFlight = false;
let pollQueued = false;

function buildNav() {
  const buttons = stages.map((stage, idx) =>
    el('button', {
      type: 'button',
      class: `nav-item${idx === currentIndex ? ' active' : ''}`,
      'aria-current': idx === currentIndex ? 'page' : null,
      onclick: () => selectStage(idx),
    },
      el('span', { class: 'nav-num', text: stage.key }),
      el('span', { text: stage.title }),
    ),
  );
  navList.replaceChildren(...buttons);
}

function indexFromHash() {
  const raw = window.location.hash.replace(/^#/, '');
  const found = stages.findIndex((s) => s.key === raw);
  return found >= 0 ? found : 0;
}

function selectStage(idx, updateHash = true) {
  const clamped = Math.max(0, Math.min(stages.length - 1, idx));
  currentIndex = clamped;
  const stage = stages[currentIndex];
  if (updateHash && window.location.hash !== `#${stage.key}`) {
    window.location.hash = `#${stage.key}`;
  }
  buildNav();
  stage.render(stageRoot);
  pollNow();
}

function showToast(msg) {
  toastEl.textContent = msg;
  toastEl.classList.add('visible');
  if (toastTimer) clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toastEl.classList.remove('visible'), 2200);
}

async function handleReset() {
  if (resetting) return;
  resetting = true;
  resetBtn.disabled = true;
  try {
    await reset();
    stages[currentIndex].render(stageRoot);
    showToast('Back to the seed data');
    await pollNow();
  } catch (err) {
    showToast(`Reset error: ${err.message}`);
  } finally {
    resetting = false;
    resetBtn.disabled = false;
  }
}

function renderTeamBar(team) {
  sysTeamName.textContent = `Team ${team.id} · ${team.name}`;
  const diff = team.budgetMinor - team.availableMinor;
  const ok = diff === team.heldMinor;
  const checkSpan = ok
    ? el('span', { class: 'check-ok', text: 'budget − available = held ✓' })
    : el('span', { class: 'check-bad', text: `budget − available (${rupees(diff)}) ≠ held (${rupees(team.heldMinor)}) ✗` });
  sysTeamNumbers.replaceChildren(
    `Available ${rupees(team.availableMinor)} of ${rupees(team.budgetMinor)} · Held ${rupees(team.heldMinor)} · `,
    checkSpan,
  );
  const pct = team.budgetMinor > 0
    ? Math.max(0, Math.min(100, (team.availableMinor / team.budgetMinor) * 100))
    : 0;
  sysTeamGauge.style.width = `${pct}%`;
  sysTeamGauge.style.background = pct === 0 ? 'var(--bad)' : pct <= 20 ? 'var(--warn)' : 'var(--ok)';
}

function renderOutboxBar(alerts) {
  sysOutboxCount.textContent = `${alerts.length} ${alerts.length === 1 ? 'row' : 'rows'}`;
  if (!alerts.length) {
    sysOutboxList.replaceChildren(el('div', { class: 'outbox-empty', text: 'No alerts yet' }));
    return;
  }
  const newestFive = alerts.slice(-5).reverse();
  const rows = newestFive.map((a) => {
    const delivered = Boolean(a.deliveredAt);
    const shortKey = a.eventKey.length > 24 ? `${a.eventKey.slice(0, 22)}…` : a.eventKey;
    const errSnippet = a.lastError ? a.lastError.replace(/^.*:\s*/, '').slice(0, 22) : '—';
    return el('div', { class: 'outbox-row', title: a.eventKey },
      el('span', { text: `${a.type} · ${shortKey} · ${a.attempts}` }),
      el('span', { class: 'muted', text: `· ${errSnippet} ·` }),
      el('span', {
        class: delivered ? 'status-ok' : 'status-warn',
        text: delivered ? 'delivered ✓' : 'pending',
      }),
    );
  });
  sysOutboxList.replaceChildren(...rows);
}

function renderReceiverBar(inbox) {
  const isUp = Boolean(inbox.up);
  const count = Array.isArray(inbox.alerts) ? inbox.alerts.length : 0;
  sysWebhookLine.replaceChildren(
    'Webhook ',
    el('span', { class: isUp ? 'status-ok' : 'status-bad', text: isUp ? '● up' : '● down' }),
    ` · inbox ${count}`,
  );
  const dups = inbox.duplicates ?? 0;
  sysWebhookSub.textContent = `${dups} ${dups === 1 ? 'duplicate' : 'duplicates'} ignored`;
}

async function pollNow() {
  if (pollInFlight) {
    pollQueued = true;
    return;
  }
  pollInFlight = true;
  try {
    const stage = stages[currentIndex];
    const teamId = stage.teamId ?? 1;
    const [teamRes, alertsRes, inboxRes] = await Promise.allSettled([
      api('GET', `/teams/${teamId}`, undefined, { silent: true }),
      api('GET', '/alerts', undefined, { silent: true }),
      receiver('GET', '/inbox'),
    ]);

    const appDown =
      teamRes.status === 'rejected' ||
      alertsRes.status === 'rejected' ||
      teamRes.value.status === 502 ||
      alertsRes.value.status === 502;

    bannerEl.hidden = !appDown;

    const snapshot = { team: null, alerts: null, inbox: null };
    if (teamRes.status === 'fulfilled' && teamRes.value.status === 200 && teamRes.value.body) {
      snapshot.team = teamRes.value.body;
      renderTeamBar(snapshot.team);
    }
    if (alertsRes.status === 'fulfilled' && alertsRes.value.status === 200 && Array.isArray(alertsRes.value.body)) {
      snapshot.alerts = alertsRes.value.body;
      renderOutboxBar(snapshot.alerts);
    }
    if (inboxRes.status === 'fulfilled' && inboxRes.value.status === 200 && inboxRes.value.body) {
      snapshot.inbox = inboxRes.value.body;
      renderReceiverBar(snapshot.inbox);
    }
    if (typeof stage.onPoll === 'function') {
      stage.onPoll(snapshot);
    }
  } finally {
    pollInFlight = false;
    if (pollQueued) {
      pollQueued = false;
      pollNow();
    }
  }
}

resetBtn.addEventListener('click', handleReset);

window.addEventListener('hashchange', () => {
  const idx = indexFromHash();
  if (idx !== currentIndex) {
    selectStage(idx, false);
  }
});

window.addEventListener('keydown', (ev) => {
  if (ev.metaKey || ev.ctrlKey || ev.altKey) return;
  const tag = document.activeElement?.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;

  if (ev.key === 'ArrowRight') {
    ev.preventDefault();
    selectStage(currentIndex + 1);
  } else if (ev.key === 'ArrowLeft') {
    ev.preventDefault();
    selectStage(currentIndex - 1);
  } else if (ev.key.length === 1 && ev.key >= '0' && ev.key < String(stages.length)) {
    ev.preventDefault();
    selectStage(Number(ev.key));
  } else if (ev.key === 'r' || ev.key === 'R') {
    ev.preventDefault();
    handleReset();
  } else if (ev.key === 'Enter') {
    if (tag === 'BUTTON' || tag === 'SUMMARY' || tag === 'A') return;
    const stage = stages[currentIndex];
    if (typeof stage.run === 'function') {
      ev.preventDefault();
      stage.run();
    }
  }
});

currentIndex = indexFromHash();
selectStage(currentIndex, false);
onWire(() => pollNow());
setInterval(pollNow, 500);
