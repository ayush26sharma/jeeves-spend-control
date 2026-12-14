import { api, receiver, burst, rupees, el, onWire } from './lib.js';

let clearWireSub = null;

function bindWirePanel() {
  if (clearWireSub) {
    clearWireSub();
    clearWireSub = null;
  }
  const summary = el('summary', { text: 'Wire · no stage request sent yet' });
  const reqPre = el('pre', { class: 'wire-pre', text: '// request JSON' });
  const resPre = el('pre', { class: 'wire-pre', text: '// response JSON' });
  const details = el('details', { class: 'wire-panel' },
    summary,
    el('div', { class: 'wire-grid' }, reqPre, resPre),
  );
  clearWireSub = onWire((ex) => {
    summary.textContent = `Wire · ${ex.method} ${ex.path} → ${ex.status} (${ex.ms} ms)`;
    reqPre.textContent = ex.request ? JSON.stringify(ex.request, null, 2) : '// (no request body)';
    resPre.textContent = ex.response ? JSON.stringify(ex.response, null, 2) : '// (empty response)';
  });
  return details;
}

function whyStrip(prose, sqlLine, testNames) {
  const chips = [];
  testNames.forEach((name, idx) => {
    if (idx > 0) chips.push(', ');
    chips.push(el('code', { text: name }));
  });
  return el('section', { class: 'why-strip' },
    el('div', { class: 'why-prose' },
      el('strong', { text: 'Why it holds: ' }),
      prose,
    ),
    el('div', { class: 'why-sql', text: sqlLine }),
    el('div', { class: 'proven-line' }, 'Proven by: ', ...chips),
  );
}

function metricCard(initialValue, label, tone = '') {
  const valEl = el('div', { class: `metric-value ${tone}`.trim(), text: initialValue });
  const card = el('div', { class: 'metric-card' },
    valEl,
    el('div', { class: 'metric-label', text: label }),
  );
  return { card, set(v, newTone) {
    valEl.textContent = String(v);
    if (newTone !== undefined) {
      valEl.className = `metric-value ${newTone}`.trim();
    }
  } };
}

function flowSteps(items) {
  const out = [];
  items.forEach((item, idx) => {
    if (idx > 0) {
      out.push(el('span', { class: 'flow-arrow', text: '→' }));
    }
    out.push(el('span', { class: `flow-node ${item.cls || ''}`.trim(), text: item.label }));
  });
  return out;
}

/* Stage 0 · Story */
function createStoryStage() {
  return {
    key: '0',
    title: 'Story',
    kicker: 'Stage 0',
    teamId: null,
    render(root) {
      if (clearWireSub) { clearWireSub(); clearWireSub = null; }
      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 0 · Overview' }),
          el('h1', { class: 'stage-title', text: 'Card spend control' }),
          el('p', {
            class: 'stage-setup',
            text: 'Many cards share one team budget. Swipes arrive at the same moment, the network retries, and fraudsters test stolen cards.',
          }),
        ),
      );

      const guarantees = el('div', { class: 'story-grid' },
        el('article', { class: 'card-panel' },
          el('h2', { class: 'guarantee-title' }, el('span', { class: 'dot dot-ok' }), 'Never over budget'),
          el('p', {
            class: 'guarantee-desc',
            text: 'One conditional UPDATE checks and deducts inside each swipe transaction, serializing concurrent swipes on the team row with a schema CHECK backstop.',
          }),
        ),
        el('article', { class: 'card-panel' },
          el('h2', { class: 'guarantee-title' }, el('span', { class: 'dot dot-warn' }), 'Stops card testing'),
          el('p', {
            class: 'guarantee-desc',
            text: 'Each swipe locks its card row before its team row. Attempts 1–5 pass to spend rules, 6–9 decline, and attempt 10 within 60 s freezes the card.',
          }),
        ),
        el('article', { class: 'card-panel' },
          el('h2', { class: 'guarantee-title' }, el('span', { class: 'dot dot-accent' }), 'Each alert exactly once'),
          el('p', {
            class: 'guarantee-desc',
            text: 'Crossing 80% or 100% writes to a transactional outbox with a unique event key. A background sender retries with backoff and an Idempotency-Key.',
          }),
        ),
      );

      const diagram = el('section', { class: 'diagram-box' },
        el('div', { class: 'diagram-label', text: 'Single-transaction request path & outbox delivery' }),
        el('div', { class: 'flow-track' },
          ...flowSteps([
            { label: 'Network' },
            { label: 'POST /authorizations', cls: 'highlight' },
            { label: 'lock card' },
            { label: 'lock team' },
            { label: 'checks' },
            { label: 'reserve (conditional UPDATE)', cls: 'highlight' },
            { label: 'insert row' },
            { label: 'commit' },
          ]),
        ),
        el('div', { class: 'flow-branch' },
          el('span', { class: 'flow-arrow', text: '↳' }),
          ...flowSteps([
            { label: 'alerts outbox', cls: 'outbox' },
            { label: 'sender' },
            { label: 'webhook', cls: 'outbox' },
          ]),
        ),
      );

      root.replaceChildren(header, guarantees, diagram);
    },
  };
}

/* Stage 1 · Budget race */
function createRaceStage() {
  let runFn = null;
  return {
    key: '1',
    title: 'Budget race',
    kicker: 'Stage 1',
    teamId: 1,
    run() { return runFn ? runFn() : Promise.resolve(); },
    render(root) {
      let running = false;
      const tiles = Array.from({ length: 50 }, (_, idx) =>
        el('div', { class: 'tile', text: String(idx + 1) }),
      );
      const tileDetail = el('div', {
        class: 'tile-detail',
        text: 'Press Run to release 50 × ₹1,000 swipes at once across cards 1–50. Hover any tile to inspect its answer.',
      });
      const hintEl = el('div', {
        class: 'hint-banner',
        hidden: 'hidden',
        text: 'Reset to run this again from the start',
      });
      hintEl.hidden = true;

      const mApproved = metricCard('—', 'approved', 'ok');
      const mDeclined = metricCard('—', 'declined', 'bad');
      const mLeft = metricCard('₹10,000', 'left');
      const mOverspent = metricCard('0', 'overspent', 'ok');

      const runBtn = el('button', {
        type: 'button',
        class: 'btn btn-primary',
        onclick: () => execute(),
      }, 'Run 50 swipes');

      async function execute() {
        if (running) return;
        running = true;
        runBtn.disabled = true;
        hintEl.hidden = true;
        tiles.forEach((t, idx) => {
          t.className = 'tile';
          t.textContent = String(idx + 1);
          t.removeAttribute('title');
          t.onmouseenter = null;
        });

        let arrived = 0;
        let approved = 0;
        let declined = 0;
        mApproved.set('0', 'ok');
        mDeclined.set('0', 'bad');

        try {
          await burst({ firstCard: 1, cardCount: 50, swipes: 50, amount: 100000 }, (line) => {
            if (line.i === undefined) return;
            const tile = tiles[arrived];
            arrived += 1;
            const decision = line.body?.decision || 'ERROR';
            const reason = line.body?.reason;
            if (decision === 'APPROVED') {
              approved += 1;
              if (tile) {
                tile.className = 'tile ok arrived';
                tile.textContent = '✓';
              }
            } else {
              declined += 1;
              if (tile) {
                tile.className = 'tile bad arrived';
                tile.textContent = '✕';
              }
            }
            const summary = `Arrival #${arrived} · Card ${line.cardId} · ${decision}${reason ? ' (' + reason + ')' : ''} · ${line.ms} ms`;
            if (tile) {
              tile.title = summary;
              tile.onmouseenter = () => { tileDetail.textContent = summary; };
            }
            mApproved.set(approved, approved > 0 ? 'ok' : '');
            mDeclined.set(declined, 'bad');
          });

          const teamRes = await api('GET', '/teams/1', undefined, { silent: true });
          if (teamRes.status === 200 && teamRes.body) {
            const t = teamRes.body;
            const overspentMinor = Math.max(0, t.heldMinor - t.budgetMinor, -t.availableMinor);
            mLeft.set(rupees(t.availableMinor));
            mOverspent.set(overspentMinor === 0 ? '0' : rupees(overspentMinor), overspentMinor === 0 ? 'ok' : 'bad');
          }
          tileDetail.textContent = `Completed 50 swipes: ${approved} APPROVED, ${declined} BUDGET_EXCEEDED. Hover any tile to inspect card & latency.`;
          if (approved === 0) {
            hintEl.hidden = false;
          }
        } finally {
          running = false;
          runBtn.disabled = false;
        }
      }

      runFn = execute;

      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 1' }),
          el('h1', { class: 'stage-title', text: 'Budget race' }),
          el('p', {
            class: 'stage-setup',
            text: '50 Marketing employees swipe ₹1,000 at the same moment. The team budget is ₹10,000.',
          }),
        ),
        el('div', { class: 'stage-controls' }, runBtn),
      );

      const visual = el('section', { class: 'race-layout' },
        el('div', { class: 'tile-grid-50' }, ...tiles),
        el('div', { class: 'race-inspector' },
          el('div', { class: 'legend-row' },
            el('span', { class: 'legend-item' }, el('span', { class: 'legend-swatch swatch-ok' }), 'APPROVED'),
            el('span', { class: 'legend-item' }, el('span', { class: 'legend-swatch swatch-bad' }), 'BUDGET_EXCEEDED'),
          ),
          tileDetail,
          el('div', {
            class: 'callout-line',
            text: 'A naive read-then-write approved all 50 — ₹50,000 on a ₹10,000 budget (BudgetRaceTest, test 6).',
          }),
        ),
      );

      const results = el('div', { class: 'metrics-row' },
        mApproved.card, mDeclined.card, mLeft.card, mOverspent.card,
      );

      const why = whyStrip(
        'Each swipe checks and deducts in one statement; Postgres makes swipes on one team take turns.',
        'UPDATE teams SET available_minor = available_minor - :amount WHERE id = :team AND available_minor >= :amount',
        ['BudgetRaceTest', 'MixedLoadTest'],
      );

      root.replaceChildren(header, hintEl, visual, results, why, bindWirePanel());
    },
  };
}

/* Stage 2 · Retry storm */
function createRetryStage() {
  let runFn = null;
  return {
    key: '2',
    title: 'Retry storm',
    kicker: 'Stage 2',
    teamId: 5,
    run() { return runFn ? runFn() : Promise.resolve(); },
    render(root) {
      let running = false;
      let sharedId = null;

      const copyPills = Array.from({ length: 10 }, (_, idx) =>
        el('div', { class: 'copy-pill' },
          el('span', { text: `Copy #${idx + 1}` }),
          el('span', { class: 'copy-state', text: 'waiting' }),
        ),
      );

      const ledgerCard = el('div', { class: 'ledger-card' },
        el('div', { class: 'muted', text: 'Stored authorization row (GET /authorizations/{id})' }),
        el('div', { text: 'Run the 10-way retry burst to inspect the single committed row.' }),
      );

      const conflictBox = el('div', { class: 'conflict-box', hidden: 'hidden' });
      conflictBox.hidden = true;

      const mAnswers = metricCard('—', 'answers', 'accent');
      const mIdentical = metricCard('—', 'identical decision', 'ok');
      const mRows = metricCard('—', 'row', 'ok');
      const mHeld = metricCard('₹0', 'held');

      const reuseBtn = el('button', {
        type: 'button',
        class: 'btn',
        disabled: true,
        onclick: () => reuseWithDifferentAmount(),
      }, 'Reuse the id for ₹9,000');

      const runBtn = el('button', {
        type: 'button',
        class: 'btn btn-primary',
        onclick: () => execute(),
      }, 'Run 10× same id');

      async function execute() {
        if (running) return;
        running = true;
        runBtn.disabled = true;
        reuseBtn.disabled = true;
        conflictBox.hidden = true;
        sharedId = null;

        copyPills.forEach((pill, idx) => {
          pill.className = 'copy-pill';
          pill.replaceChildren(
            el('span', { text: `Copy #${idx + 1}` }),
            el('span', { text: 'in flight…' }),
          );
        });

        let count = 0;
        const decisions = new Set();

        try {
          await burst({ firstCard: 71, cardCount: 1, swipes: 10, amount: 250000, sameId: true }, (line) => {
            if (line.start && line.networkAuthId) {
              sharedId = line.networkAuthId;
            }
            if (line.i === undefined) return;
            const pill = copyPills[count];
            count += 1;
            const dec = line.body?.decision || `HTTP ${line.status}`;
            decisions.add(`${dec}:${line.body?.reason ?? ''}`);
            if (pill) {
              pill.className = dec === 'APPROVED' ? 'copy-pill ok' : 'copy-pill';
              pill.replaceChildren(
                el('span', { text: `Copy #${count}` }),
                el('span', { text: `${dec} (${line.ms} ms)` }),
              );
            }
            mAnswers.set(count, 'accent');
            mIdentical.set(decisions.size, decisions.size === 1 ? 'ok' : 'bad');
          });

          if (sharedId) {
            const stored = await api('GET', `/authorizations/${sharedId}`);
            if (stored.status === 200 && stored.body) {
              const r = stored.body;
              mRows.set('1', 'ok');
              ledgerCard.className = 'ledger-card stored';
              ledgerCard.replaceChildren(
                el('div', { class: 'status-ok', text: '1 stored row in authorizations' }),
                el('div', { text: `networkAuthId: ${r.networkAuthId}` }),
                el('div', { text: `cardId: ${r.cardId} · amount: ${rupees(r.amountMinor)} · mcc: ${r.mcc}` }),
                el('div', { text: `status: ${r.status}` }),
              );
              reuseBtn.disabled = false;
            }
          }

          const teamRes = await api('GET', '/teams/5', undefined, { silent: true });
          if (teamRes.status === 200 && teamRes.body) {
            mHeld.set(rupees(teamRes.body.heldMinor));
          }
        } finally {
          running = false;
          runBtn.disabled = false;
        }
      }

      async function reuseWithDifferentAmount() {
        if (!sharedId || running) return;
        reuseBtn.disabled = true;
        try {
          const res = await api('POST', '/authorizations', {
            networkAuthId: sharedId,
            cardId: 71,
            amountMinor: 900000,
            merchantName: 'Demo Merchant',
            mcc: '5734',
          });
          const detail = res.body?.detail || 'networkAuthId already used for a different swipe';
          conflictBox.textContent = `${res.status} Conflict — ${detail}`;
          conflictBox.hidden = false;
        } finally {
          reuseBtn.disabled = false;
        }
      }

      runFn = execute;

      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 2' }),
          el('h1', { class: 'stage-title', text: 'Retry storm' }),
          el('p', {
            class: 'stage-setup',
            text: 'The network times out and sends the same swipe 10 times at once.',
          }),
        ),
        el('div', { class: 'stage-controls' }, reuseBtn, runBtn),
      );

      const visual = el('section', { class: 'retry-layout' },
        el('div', { class: 'retry-copies' }, ...copyPills),
        el('div', { class: 'converge-arrow', text: '⇉' }),
        el('div', null, ledgerCard, conflictBox),
      );

      const results = el('div', { class: 'metrics-row' },
        mAnswers.card, mIdentical.card, mRows.card, mHeld.card,
      );

      const why = whyStrip(
        "The row is keyed by the network's id and inserted last; a copy that loses the race rolls back, money included, and answers from the stored row.",
        'network_auth_id text PRIMARY KEY',
        ['DuplicateSwipeTest', 'SwipeApiTest'],
      );

      root.replaceChildren(header, visual, results, why, bindWirePanel());
    },
  };
}

/* Stage 3 · Card testing */
function createCardTestingStage() {
  let runFn = null;
  return {
    key: '3',
    title: 'Card testing',
    kicker: 'Stage 3',
    teamId: 2,
    run() { return runFn ? runFn() : Promise.resolve(); },
    render(root) {
      let running = false;
      const markers = Array.from({ length: 30 }, (_, idx) =>
        el('div', { class: 'tile', text: String(idx + 1) }),
      );
      const cardBadge = el('span', { class: 'card-badge active', text: 'Card 52 · ACTIVE' });
      const postUnfreezeEl = el('span', { class: 'post-unfreeze-pill', hidden: 'hidden' });
      postUnfreezeEl.hidden = true;

      const hintEl = el('div', {
        class: 'hint-banner',
        hidden: 'hidden',
        text: 'Reset to run this again from the start',
      });
      hintEl.hidden = true;

      const mApproved = metricCard('—', 'approved', 'ok');
      const mSlowed = metricCard('—', 'slowed', 'warn');
      const mFroze = metricCard('—', 'froze', 'bad');
      const mRefused = metricCard('—', 'refused', 'bad');

      const unfreezeBtn = el('button', {
        type: 'button',
        class: 'btn',
        disabled: true,
        onclick: () => doUnfreeze(),
      }, 'Unfreeze card 52');

      const tryOneBtn = el('button', {
        type: 'button',
        class: 'btn',
        disabled: true,
        onclick: () => doTryOne(),
      }, 'Try one swipe');

      const runBtn = el('button', {
        type: 'button',
        class: 'btn btn-primary',
        onclick: () => execute(),
      }, 'Run 30 × ₹10 burst');

      async function execute() {
        if (running) return;
        running = true;
        runBtn.disabled = true;
        unfreezeBtn.disabled = true;
        tryOneBtn.disabled = true;
        postUnfreezeEl.hidden = true;
        hintEl.hidden = true;

        markers.forEach((m, idx) => {
          m.className = 'tile';
          m.textContent = String(idx + 1);
          m.removeAttribute('title');
        });

        let arrived = 0;
        let approved = 0;
        let slowed = 0;
        let froze = 0;
        let refused = 0;

        try {
          await burst({ firstCard: 52, cardCount: 1, swipes: 30, amount: 1000 }, (line) => {
            if (line.i === undefined) return;
            const tile = markers[arrived];
            arrived += 1;
            const dec = line.body?.decision;
            const reason = line.body?.reason;
            if (dec === 'APPROVED') {
              approved += 1;
              if (tile) tile.className = 'tile ok arrived';
            } else if (reason === 'VELOCITY_LIMIT') {
              slowed += 1;
              if (tile) tile.className = 'tile warn arrived';
            } else if (reason === 'VELOCITY_FREEZE') {
              froze += 1;
              if (tile) {
                tile.className = 'tile freeze arrived';
                tile.textContent = '❄';
              }
              cardBadge.className = 'card-badge frozen';
              cardBadge.textContent = 'Card 52 · FROZEN ❄';
            } else if (reason === 'CARD_FROZEN') {
              refused += 1;
              if (tile) tile.className = 'tile bad-muted arrived';
              cardBadge.className = 'card-badge frozen';
              cardBadge.textContent = 'Card 52 · FROZEN ❄';
            }
            if (tile) {
              tile.title = `Attempt #${arrived} · ${dec}${reason ? ' (' + reason + ')' : ''} · ${line.ms} ms`;
            }
            mApproved.set(approved, approved > 0 ? 'ok' : '');
            mSlowed.set(slowed, 'warn');
            mFroze.set(froze, 'bad');
            mRefused.set(refused, 'bad');
          });

          unfreezeBtn.disabled = false;
          if (approved === 0) {
            hintEl.hidden = false;
          }
        } finally {
          running = false;
          runBtn.disabled = false;
        }
      }

      async function doUnfreeze() {
        if (running) return;
        unfreezeBtn.disabled = true;
        const res = await api('POST', '/cards/52/unfreeze');
        if (res.status === 200 && res.body?.status === 'ACTIVE') {
          cardBadge.className = 'card-badge active';
          cardBadge.textContent = 'Card 52 · ACTIVE';
          tryOneBtn.disabled = false;
        } else {
          unfreezeBtn.disabled = false;
        }
      }

      async function doTryOne() {
        if (running) return;
        tryOneBtn.disabled = true;
        let outcome = 'DECLINED';
        await burst({ firstCard: 52, cardCount: 1, swipes: 1, amount: 1000 }, (line) => {
          if (line.i !== undefined) {
            outcome = line.body?.reason ? `${line.body.decision} (${line.body.reason})` : line.body?.decision;
          }
        });
        postUnfreezeEl.textContent = `Next swipe after unfreeze: ${outcome} ✓`;
        postUnfreezeEl.hidden = false;
        tryOneBtn.disabled = false;
      }

      runFn = execute;

      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 3' }),
          el('h1', { class: 'stage-title', text: 'Card testing' }),
          el('p', {
            class: 'stage-setup',
            text: 'A fraudster tests a stolen card with 30 ₹10 swipes at once.',
          }),
        ),
        el('div', { class: 'stage-controls' }, unfreezeBtn, tryOneBtn, runBtn),
      );

      const visual = el('section', { class: 'cardtest-panel' },
        el('div', { class: 'cardtest-top' },
          el('div', { style: { display: 'flex', alignItems: 'center', gap: '10px', flexWrap: 'wrap' } },
            cardBadge,
            postUnfreezeEl,
          ),
          el('div', { class: 'legend-row' },
            el('span', { class: 'legend-item' }, el('span', { class: 'legend-swatch swatch-ok' }), '1–5 approved'),
            el('span', { class: 'legend-item' }, el('span', { class: 'legend-swatch swatch-warn' }), '6–9 VELOCITY_LIMIT'),
            el('span', { class: 'legend-item' }, el('span', { class: 'legend-swatch swatch-freeze' }), '10th ❄ VELOCITY_FREEZE'),
            el('span', { class: 'legend-item' }, el('span', { class: 'legend-swatch swatch-muted' }), '11–30 CARD_FROZEN'),
          ),
        ),
        el('div', { class: 'attempt-strip' }, ...markers),
      );

      const results = el('div', { class: 'metrics-row' },
        mApproved.card, mSlowed.card, mFroze.card, mRefused.card,
      );

      const why = whyStrip(
        "Each swipe locks its card first, so counting the card's last 60 s of attempts is exact.",
        'attempts 1–5 → rules · 6–9 → VELOCITY_LIMIT · 10th → freeze + alert',
        ['CardTestingTest'],
      );

      root.replaceChildren(header, hintEl, visual, results, why, bindWirePanel());
    },
  };
}

/* Stage 4 · Webhook outage */
function createWebhookStage() {
  let runFn = null;
  let pollHandler = null;
  return {
    key: '4',
    title: 'Webhook outage',
    kicker: 'Stage 4',
    teamId: 4,
    run() { return runFn ? runFn() : Promise.resolve(); },
    onPoll(snapshot) { if (pollHandler) pollHandler(snapshot); },
    render(root) {
      let running = false;
      let webhookUp = true;
      let switching = false;

      const nudgeEl = el('div', {
        class: 'hint-banner',
        hidden: 'hidden',
        text: 'Switch the webhook off first to see retries',
      });
      nudgeEl.hidden = true;

      const switchBtn = el('button', {
        type: 'button',
        class: 'webhook-switch is-up',
        onclick: () => toggleWebhook(),
      }, 'Webhook: up');

      const runBtn = el('button', {
        type: 'button',
        class: 'btn btn-primary',
        onclick: () => execute(),
      }, 'Run 10 × ₹2,000 burst');

      const outboxCol = el('div', { class: 'webhook-col' },
        el('div', { class: 'col-title' },
          el('span', { text: 'Outbox rows (Team 4 · Sales)' }),
          el('span', { class: 'mono', text: 'GET /alerts' }),
        ),
        el('div', { class: 'outbox-empty', text: 'No alerts for Team 4 yet. Switch webhook off, then press Run.' }),
      );

      const inboxCol = el('div', { class: 'webhook-col' },
        el('div', { class: 'col-title' },
          el('span', { text: 'Webhook receiver inbox' }),
          el('span', { class: 'mono', text: 'Idempotency-Key deduped' }),
        ),
        el('div', { class: 'outbox-empty', text: 'Inbox empty while receiver is down or before crossing 80%.' }),
      );

      const mAlerts = metricCard('0', 'alerts', 'accent');
      const mAttempts = metricCard('0', 'attempts', 'warn');
      const mDelivered = metricCard('0', 'delivered once each', 'ok');
      const mDups = metricCard('0', 'duplicates processed', 'ok');

      function updateSwitchUi(isUp) {
        webhookUp = isUp;
        switchBtn.className = `webhook-switch ${isUp ? 'is-up' : 'is-down'}`;
        switchBtn.textContent = isUp ? 'Webhook: up' : 'Webhook: down';
      }

      async function toggleWebhook() {
        if (switching) return;
        switching = true;
        try {
          const target = webhookUp ? '/down' : '/up';
          await receiver('POST', target);
          updateSwitchUi(!webhookUp);
          if (!webhookUp) nudgeEl.hidden = true;
        } finally {
          switching = false;
        }
      }

      function shortTime(iso) {
        if (!iso) return '—';
        try {
          return new Date(iso).toISOString().slice(11, 21) + 'Z';
        } catch {
          return iso;
        }
      }

      pollHandler = ({ alerts, inbox }) => {
        if (inbox && !switching) {
          updateSwitchUi(Boolean(inbox.up));
        }
        if (Array.isArray(alerts)) {
          const t4 = alerts.filter((a) => a.eventKey.endsWith(':4'));
          const totalAttempts = t4.reduce((sum, a) => sum + (a.attempts || 0), 0);
          const deliveredCount = t4.filter((a) => Boolean(a.deliveredAt)).length;
          mAlerts.set(t4.length, 'accent');
          mAttempts.set(totalAttempts, totalAttempts > 0 ? 'warn' : '');
          mDelivered.set(
            t4.length > 0 && deliveredCount === t4.length ? `${deliveredCount} / ${t4.length}` : String(deliveredCount),
            deliveredCount === t4.length && t4.length > 0 ? 'ok' : '',
          );

          const headerNode = outboxCol.firstChild;
          if (!t4.length) {
            outboxCol.replaceChildren(
              headerNode,
              el('div', { class: 'outbox-empty', text: 'No alerts for Team 4 yet. Switch webhook off, then press Run.' }),
            );
          } else {
            const cards = t4.map((a) => {
              const done = Boolean(a.deliveredAt);
              return el('div', { class: `alert-card ${done ? 'delivered' : 'retrying'}` },
                el('div', { class: 'alert-card-head' },
                  el('span', { text: `${a.type} (${a.eventKey})` }),
                  el('span', { class: done ? 'status-ok' : 'status-warn', text: done ? 'delivered ✓' : 'retrying…' }),
                ),
                el('div', { text: `failed attempts: ${a.attempts} · lastError: ${a.lastError || '—'}` }),
                el('div', {
                  class: 'muted',
                  text: done
                    ? `deliveredAt: ${shortTime(a.deliveredAt)}`
                    : `nextAttemptAt: ${shortTime(a.nextAttemptAt)}`,
                }),
              );
            });
            outboxCol.replaceChildren(headerNode, ...cards);
          }
        }

        if (inbox && Array.isArray(inbox.alerts)) {
          const t4In = inbox.alerts.filter((item) => String(item.key).endsWith(':4'));
          const dupCount = t4In.length - new Set(t4In.map((item) => item.key)).size;
          mDups.set(dupCount, dupCount === 0 ? 'ok' : 'bad');
          const headerNode = inboxCol.firstChild;
          if (!t4In.length) {
            inboxCol.replaceChildren(
              headerNode,
              el('div', {
                class: 'outbox-empty',
                text: webhookUp
                  ? 'Waiting for Team 4 alerts…'
                  : 'Receiver is DOWN (answering HTTP 503) — nothing delivered yet.',
              }),
            );
          } else {
            const entries = t4In.map((item) =>
              el('div', { class: 'inbox-entry' },
                el('div', { class: 'status-ok', text: `Idempotency-Key: ${item.key}` }),
                el('div', { class: 'muted', text: JSON.stringify(item.body) }),
              ),
            );
            inboxCol.replaceChildren(headerNode, ...entries);
          }
        }
      };

      async function execute() {
        if (running) return;
        running = true;
        runBtn.disabled = true;
        if (webhookUp) {
          nudgeEl.textContent = 'Switch the webhook off first to see retries';
          nudgeEl.hidden = false;
        } else {
          nudgeEl.hidden = true;
        }
        let approved = 0;
        try {
          await burst({ firstCard: 61, cardCount: 10, swipes: 10, amount: 200000 }, (line) => {
            if (line.i !== undefined && line.body?.decision === 'APPROVED') {
              approved += 1;
            }
          });
          if (approved === 0) {
            nudgeEl.textContent = 'Reset to run this again from the start';
            nudgeEl.hidden = false;
          }
        } finally {
          running = false;
          runBtn.disabled = false;
        }
      }

      runFn = execute;

      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 4' }),
          el('h1', { class: 'stage-title', text: 'Webhook outage' }),
          el('p', {
            class: 'stage-setup',
            text: "The customer's webhook goes down just as Sales spends its whole ₹20,000 budget.",
          }),
        ),
        el('div', { class: 'stage-controls' }, switchBtn, runBtn),
      );

      const visual = el('section', { class: 'webhook-grid' }, outboxCol, inboxCol);
      const results = el('div', { class: 'metrics-row' },
        mAlerts.card, mAttempts.card, mDelivered.card, mDups.card,
      );
      const why = whyStrip(
        "The alert row is written in the swipe's own transaction, with a unique key; a sender retries with backoff and sends an Idempotency-Key.",
        'event_key text NOT NULL UNIQUE · INSERT … ON CONFLICT (event_key) DO NOTHING',
        ['BudgetAlertsTest', 'AlertDeliveryTest', 'AlertBackoffTest'],
      );

      root.replaceChildren(header, nudgeEl, visual, results, why, bindWirePanel());
    },
  };
}

/* Stage 5 · Swipe terminal */
function createTerminalStage() {
  let runFn = null;
  const PRESETS = [
    { label: 'Cafe ₹500', sub: 'card 72 · mcc 5814', cardId: 72, amountMinor: 50000, merchantName: 'Cafe', mcc: '5814' },
    { label: 'Casino ₹500', sub: 'card 73 · mcc 7995', cardId: 73, amountMinor: 50000, merchantName: 'Casino', mcc: '7995' },
    { label: 'Laptop ₹6,000', sub: 'card 74 · mcc 5732', cardId: 74, amountMinor: 600000, merchantName: 'Laptop store', mcc: '5732' },
    { label: 'Frozen card ₹500', sub: 'card 75 · mcc 5814', cardId: 75, amountMinor: 50000, merchantName: 'Cafe', mcc: '5814' },
    { label: 'Unknown card ₹500', sub: 'card 999999 · mcc 5814', cardId: 999999, amountMinor: 50000, merchantName: 'Cafe', mcc: '5814' },
  ];

  return {
    key: '5',
    title: 'Swipe terminal',
    kicker: 'Stage 5',
    teamId: 5,
    run() { return runFn ? runFn() : Promise.resolve(); },
    render(root) {
      const receiptList = el('section', { class: 'receipt-panel' },
        el('div', { class: 'outbox-empty', text: 'Click any preset swipe above to send a live request and inspect or reverse it.' }),
      );
      let hasRows = false;

      async function sendPreset(preset) {
        const networkAuthId = `term-${crypto.randomUUID()}`;
        const res = await api('POST', '/authorizations', {
          networkAuthId,
          cardId: preset.cardId,
          amountMinor: preset.amountMinor,
          merchantName: preset.merchantName,
          mcc: preset.mcc,
        });

        if (!hasRows) {
          hasRows = true;
          receiptList.replaceChildren();
        }

        const decision = res.body?.decision || `HTTP ${res.status}`;
        const reason = res.body?.reason;
        const chipEl = el('span', {
          class: `chip ${decision === 'APPROVED' ? 'chip-ok' : 'chip-bad'}`,
          text: decision,
        });
        const reasonEl = el('span', {
          class: 'mono muted',
          text: reason || '—',
        });
        const noteEl = el('span', { class: 'inline-note muted' });
        let reversedCount = 0;

        const revBtn = el('button', {
          type: 'button',
          class: 'btn btn-sm',
          onclick: async () => {
            revBtn.disabled = true;
            try {
              const rev = await api('POST', `/authorizations/${networkAuthId}/reverse`);
              if (rev.status === 200) {
                reversedCount += 1;
                chipEl.className = 'chip chip-rev';
                chipEl.textContent = rev.body?.status || 'REVERSED';
                noteEl.className = 'inline-note status-ok';
                noteEl.textContent = reversedCount > 1 ? '200 REVERSED (safe to repeat)' : '200 REVERSED';
              } else {
                const detail = rev.body?.detail || (rev.status === 404 ? 'not stored' : 'conflict');
                noteEl.className = 'inline-note status-bad';
                noteEl.textContent = `${rev.status} — ${detail}`;
              }
            } finally {
              revBtn.disabled = false;
            }
          },
        }, 'Reverse');

        const row = el('div', { class: 'receipt-row' },
          el('span', { style: { fontWeight: '500' }, text: preset.merchantName }),
          el('span', { class: 'mono', text: rupees(preset.amountMinor) }),
          el('span', { class: 'mono muted', text: `card ${preset.cardId}` }),
          el('span', { style: { display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' } }, chipEl, reasonEl),
          el('span', { class: 'mono muted', text: `${res.ms} ms` }),
          el('div', { class: 'reverse-cell' }, noteEl, revBtn),
        );
        receiptList.prepend(row);
      }

      runFn = () => sendPreset(PRESETS[0]);

      const presetButtons = PRESETS.map((p) =>
        el('button', {
          type: 'button',
          class: 'preset-btn',
          onclick: () => sendPreset(p),
        },
          el('span', { class: 'preset-name', text: p.label }),
          el('span', { class: 'preset-sub', text: p.sub }),
        ),
      );

      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 5' }),
          el('h1', { class: 'stage-title', text: 'Swipe terminal' }),
          el('p', {
            class: 'stage-setup',
            text: 'Walk individual swipes through the policy rule order and test idempotent or invalid reversals.',
          }),
        ),
      );

      const note = el('div', {
        class: 'terminal-note',
        text: "More than 5 swipes on one card within 60 s trips the card-testing rule — that's stage 3.",
      });

      const why = whyStrip(
        'Rules run in a fixed order — frozen, velocity, category, card limit, budget — and the first one that fails names the decline.',
        'CARD_FROZEN → VELOCITY → CATEGORY_BLOCKED → OVER_TRANSACTION_LIMIT → BUDGET_EXCEEDED',
        ['PolicyDeclineTest', 'ReversalTest'],
      );

      root.replaceChildren(
        header,
        el('div', { class: 'preset-bar' }, ...presetButtons),
        note,
        receiptList,
        why,
        bindWirePanel(),
      );
    },
  };
}

/* Stage 6 · Throughput */
function createThroughputStage() {
  let runFn = null;
  const COLS = 50;
  const ROWS = 40;
  const CELLW = 7;
  const CELLH = 4;
  const GAP = 1.5;

  return {
    key: '6',
    title: 'Throughput',
    kicker: 'Stage 6',
    teamId: 3,
    run() { return runFn ? runFn() : Promise.resolve(); },
    render(root) {
      let running = false;
      const width = Math.round(COLS * (CELLW + GAP) + GAP);
      const height = Math.round(ROWS * (CELLH + GAP) + GAP);
      const dpr = window.devicePixelRatio || 1;
      const canvas = el('canvas', {
        class: 'wall-canvas',
        width: width * dpr,
        height: height * dpr,
        style: { width: `${width}px`, height: `${height}px` },
      });
      const ctx = canvas.getContext('2d');
      ctx.scale(dpr, dpr);

      const states = new Uint8Array(COLS * ROWS); // 0 pending, 1 approved, 2 declined/err
      let dirty = true;
      let rafId = 0;

      function paintWall() {
        rafId = 0;
        if (!dirty) return;
        dirty = false;
        ctx.fillStyle = '#0b0d10';
        ctx.fillRect(0, 0, width, height);
        for (let idx = 0; idx < states.length; idx++) {
          const c = idx % COLS;
          const r = Math.trunc(idx / COLS);
          const x = GAP + c * (CELLW + GAP);
          const y = GAP + r * (CELLH + GAP);
          const st = states[idx];
          ctx.fillStyle = st === 1 ? '#3ddc97' : st === 2 ? '#ff6b5e' : '#181d24';
          ctx.fillRect(x, y, CELLW, CELLH);
        }
      }

      function schedulePaint() {
        dirty = true;
        if (!rafId) {
          rafId = requestAnimationFrame(paintWall);
        }
      }
      paintWall();

      const mPerSec = metricCard('—', 'swipes/s', 'accent');
      const mAnswered = metricCard('0', 'answered (of 2,000)');
      const mApproved = metricCard('0', 'approved', 'ok');
      const mOther = metricCard('0', 'declined / errors');

      const hintEl = el('div', {
        class: 'hint-banner',
        hidden: 'hidden',
        text: 'Reset to run this again from the start',
      });
      hintEl.hidden = true;

      const runBtn = el('button', {
        type: 'button',
        class: 'btn btn-primary',
        onclick: () => execute(),
      }, 'Run 2,000 swipes');

      async function execute() {
        if (running) return;
        running = true;
        runBtn.disabled = true;
        hintEl.hidden = true;
        states.fill(0);
        schedulePaint();

        let answered = 0;
        let approved = 0;
        let other = 0;
        mPerSec.set('…', 'accent');
        mAnswered.set('0');
        mApproved.set('0', 'ok');
        mOther.set('0');

        try {
          const done = await burst({ firstCard: 1001, cardCount: 2000, swipes: 2000, amount: 10000 }, (line) => {
            if (line.i === undefined) return;
            const ok = line.body?.decision === 'APPROVED';
            if (answered < states.length) {
              states[answered] = ok ? 1 : 2;
            }
            answered += 1;
            if (ok) approved += 1;
            else other += 1;

            if (answered % 40 === 0 || answered === 2000) {
              mAnswered.set(answered.toLocaleString('en-IN'));
              mApproved.set(approved.toLocaleString('en-IN'), approved > 0 ? 'ok' : '');
              mOther.set(other.toLocaleString('en-IN'), other > 0 ? 'bad' : '');
            }
            schedulePaint();
          });

          paintWall();
          if (done) {
            mPerSec.set(`${Number(done.perSecond).toLocaleString('en-IN')}/s`, 'accent');
          }
          mAnswered.set(answered.toLocaleString('en-IN'));
          mApproved.set(approved.toLocaleString('en-IN'), approved > 0 ? 'ok' : '');
          mOther.set(other.toLocaleString('en-IN'), other > 0 ? 'bad' : '');
          if (approved === 0) {
            hintEl.hidden = false;
          }
        } finally {
          running = false;
          runBtn.disabled = false;
        }
      }

      runFn = execute;

      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 6' }),
          el('h1', { class: 'stage-title', text: 'Throughput' }),
          el('p', {
            class: 'stage-setup',
            text: '2,000 swipes through one team row, 50 in flight, one swipe per card.',
          }),
        ),
        el('div', { class: 'stage-controls' }, runBtn),
      );

      const visual = el('section', { class: 'throughput-panel' },
        canvas,
        el('div', { class: 'throughput-caption' },
          el('p', {
            style: { margin: '0 0 10px', color: 'var(--text)', fontWeight: '500' },
            text: 'Single-team row-lock ceiling (live 50×40 canvas wall — 2,000 cells)',
          }),
          el('p', {
            style: { margin: '0' },
            text: "Measured on this machine, now. The README's figure is 1,600–2,000/s on an idle Apple M5; different teams don't contend.",
          }),
        ),
      );

      const results = el('div', { class: 'metrics-row' },
        mPerSec.card, mAnswered.card, mApproved.card, mOther.card,
      );

      const why = whyStrip(
        'Swipes on the same team serialize only for the single UPDATE statement; cards 1001–3000 keep per-card locks contention-free.',
        'UPDATE teams SET available_minor = available_minor - 10000 WHERE id = 3 AND available_minor >= 10000',
        ['scripts/Burst.java', 'scripts/demo.sh'],
      );

      root.replaceChildren(header, hintEl, visual, results, why, bindWirePanel());
    },
  };
}

/* Stage 7 · Architecture: where each guarantee is enforced. Static picture, no requests. */
const GUARANTEES = [
  { n: 1, tone: 'ok', name: 'Never over budget', where: 'teams row', how: 'conditional UPDATE, backed by CHECK (available ≥ 0)' },
  { n: 2, tone: 'violet', name: 'Safe retries', where: 'authorizations', how: "PK = the network's id, inserted last; copies replay" },
  { n: 3, tone: 'warn', name: 'Stops card testing', where: 'cards row', how: 'card lock held while counting the last 60 s' },
  { n: 4, tone: 'accent', name: 'Each alert exactly once', where: 'alerts outbox → webhook', how: "UNIQUE event_key in the swipe's tx + Idempotency-Key" },
  { n: 5, tone: 'bad', name: 'Answers on time', where: 'every wait', how: '250 ms connection · 300 ms lock · 1 s tx, else decline' },
];

function badge(n, x, y) {
  const g = GUARANTEES[n - 1];
  return `<g class="arch-badge tone-${g.tone}"><circle cx="${x}" cy="${y}" r="13"/><text x="${x}" y="${y + 4.5}">${n}</text></g>`;
}

function table(y, name, line, n) {
  return `<rect class="arch-table" x="625" y="${y}" width="330" height="78" rx="8"/>
    <text class="arch-name mono" x="645" y="${y + 32}">${name}</text>
    <text class="arch-sub mono" x="645" y="${y + 56}">${line}</text>
    ${badge(n, 930, y + 26)}`;
}

const ARCH_SVG = `
<svg class="arch-svg" viewBox="0 0 1000 470" role="img" aria-label="Architecture: card network, stateless app instances, PostgreSQL, customer webhook">
  <defs>
    <marker id="arch-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
      <path d="M0,0 L10,5 L0,10 z" class="arch-arrowhead"/>
    </marker>
  </defs>

  <rect class="arch-box" x="20" y="150" width="170" height="86" rx="10"/>
  <text class="arch-title" x="40" y="186">Card network</text>
  <text class="arch-sub" x="40" y="212">swipes · retries · reversals</text>

  <rect class="arch-ghost" x="266" y="24" width="270" height="296" rx="12"/>
  <rect class="arch-ghost" x="258" y="32" width="270" height="296" rx="12"/>
  <rect class="arch-box" x="250" y="40" width="270" height="296" rx="12"/>
  <text class="arch-title" x="270" y="72">App instances × N</text>
  <text class="arch-sub" x="270" y="94">stateless · Spring Boot · Java 21</text>
  <rect class="arch-inner" x="270" y="112" width="230" height="92" rx="8"/>
  <text class="arch-name" x="288" y="142">Authorizer</text>
  <text class="arch-sub" x="288" y="166">one short transaction per swipe</text>
  <text class="arch-sub" x="288" y="188">card lock → team lock, always</text>
  ${badge(5, 480, 132)}
  <rect class="arch-inner" x="270" y="222" width="230" height="92" rx="8"/>
  <text class="arch-name" x="288" y="252">Alert sender</text>
  <text class="arch-sub" x="288" y="276">polls due alerts, backoff ≤ 60 s</text>
  <text class="arch-sub" x="288" y="298">no transaction open during HTTP</text>

  <rect class="arch-box" x="270" y="388" width="230" height="64" rx="10"/>
  <text class="arch-title" x="288" y="416">Customer webhook</text>
  <text class="arch-sub" x="288" y="438">ignores repeated keys</text>
  ${badge(4, 480, 404)}

  <rect class="arch-db" x="600" y="14" width="380" height="446" rx="14"/>
  <text class="arch-title" x="625" y="46">PostgreSQL</text>
  <text class="arch-sub" x="760" y="46">the single source of truth</text>
  ${table(64, 'cards', 'FOR UPDATE · count last 60 s', 3)}
  ${table(156, 'teams', 'UPDATE … WHERE available ≥ amount', 1)}
  ${table(248, 'authorizations', 'PK network_auth_id · inserted last', 2)}
  ${table(340, 'alerts  (outbox)', 'UNIQUE event_key · same transaction', 4)}

  <path class="arch-edge" d="M190,193 C225,193 235,158 268,158" marker-end="url(#arch-arrow)"/>
  <text class="arch-edge-label" x="96" y="262">POST /authorizations</text>
  <text class="arch-edge-label" x="96" y="280">answer ≤ ~1.5 s</text>

  <path class="arch-edge strong" d="M500,140 C560,140 570,104 623,104" marker-end="url(#arch-arrow)"/>
  <path class="arch-edge strong" d="M500,158 C560,158 570,195 623,195" marker-end="url(#arch-arrow)"/>
  <path class="arch-edge strong" d="M500,176 C555,176 575,287 623,287" marker-end="url(#arch-arrow)"/>
  <path class="arch-edge strong" d="M500,190 C550,196 580,370 623,372" marker-end="url(#arch-arrow)"/>
  <text class="arch-step" x="540" y="112">① lock</text>
  <text class="arch-step" x="545" y="170">② reserve</text>
  <text class="arch-step" x="572" y="246">③ insert</text>
  <text class="arch-step" x="584" y="338">④ alert</text>

  <path class="arch-edge dashed" d="M623,404 C570,404 560,268 502,268" marker-end="url(#arch-arrow)"/>
  <text class="arch-edge-label" x="530" y="446">poll due</text>
  <path class="arch-edge dashed" d="M385,314 L385,386" marker-end="url(#arch-arrow)"/>
  <text class="arch-edge-label" x="394" y="356">POST + Idempotency-Key</text>
</svg>`;

function createArchitectureStage() {
  return {
    key: '7',
    title: 'Architecture',
    kicker: 'Stage 7',
    teamId: null,
    render(root) {
      if (clearWireSub) { clearWireSub(); clearWireSub = null; }
      const header = el('div', { class: 'stage-header' },
        el('div', null,
          el('div', { class: 'stage-kicker', text: 'Stage 7 · Architecture' }),
          el('h1', { class: 'stage-title', text: 'Where each guarantee lives' }),
          el('p', {
            class: 'stage-setup',
            text: 'Stateless app servers. Every guarantee is a lock, a constraint or a key in Postgres.',
          }),
        ),
      );

      const diagram = el('section', { class: 'arch-frame' });
      diagram.innerHTML = ARCH_SVG; // static markup, no user data

      const legend = el('section', { class: 'arch-legend' },
        ...GUARANTEES.map((g) => el('div', { class: 'arch-legend-row' },
          el('span', { class: `arch-pin tone-${g.tone}`, text: String(g.n) }),
          el('span', { class: 'arch-legend-name', text: g.name }),
          el('span', { class: 'arch-legend-where mono', text: g.where }),
          el('span', { class: 'arch-legend-how', text: g.how }),
        )),
      );

      const tradeoff = el('section', { class: 'why-strip' },
        el('div', { class: 'why-prose' },
          el('strong', { text: 'Trade-off: ' }),
          "one team's swipes take turns on its row: about 1,600–2,000 swipes/s per team. Teams never contend; beyond that, partition by team.",
        ),
      );

      root.replaceChildren(header, diagram, legend, tradeoff);
    },
  };
}

export const stages = [
  createStoryStage(),
  createRaceStage(),
  createRetryStage(),
  createCardTestingStage(),
  createWebhookStage(),
  createTerminalStage(),
  createThroughputStage(),
  createArchitectureStage(),
];
