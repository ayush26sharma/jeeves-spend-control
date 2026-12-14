import { api, burst, rupees, el, onWire } from './lib.js';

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

function stubStage(key, title, teamId) {
  return {
    key,
    title,
    kicker: `Stage ${key}`,
    teamId,
    render(root) {
      if (clearWireSub) { clearWireSub(); clearWireSub = null; }
      root.replaceChildren(
        el('div', { class: 'stage-header' },
          el('div', null,
            el('div', { class: 'stage-kicker', text: `Stage ${key}` }),
            el('h1', { class: 'stage-title', text: title }),
          ),
        ),
        el('div', { class: 'stub-card', text: `${title} — coming next` }),
      );
    },
  };
}

export const stages = [
  createStoryStage(),
  createRaceStage(),
  createRetryStage(),
  createCardTestingStage(),
  stubStage('4', 'Webhook outage', 4),
  stubStage('5', 'Swipe terminal', 5),
  stubStage('6', 'Throughput', 3),
];
