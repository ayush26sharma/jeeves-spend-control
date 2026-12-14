import { el } from './lib.js';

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

function renderStory(root) {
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
      el('h2', { class: 'guarantee-title' },
        el('span', { class: 'dot dot-ok' }),
        'Never over budget',
      ),
      el('p', {
        class: 'guarantee-desc',
        text: 'One conditional UPDATE checks and deducts inside each swipe transaction, serializing concurrent swipes on the team row with a schema CHECK backstop.',
      }),
    ),
    el('article', { class: 'card-panel' },
      el('h2', { class: 'guarantee-title' },
        el('span', { class: 'dot dot-warn' }),
        'Stops card testing',
      ),
      el('p', {
        class: 'guarantee-desc',
        text: 'Each swipe locks its card row before its team row. Attempts 1–5 pass to spend rules, 6–9 decline, and attempt 10 within 60 s freezes the card.',
      }),
    ),
    el('article', { class: 'card-panel' },
      el('h2', { class: 'guarantee-title' },
        el('span', { class: 'dot dot-accent' }),
        'Each alert exactly once',
      ),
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
}

function stubStage(key, title, teamId) {
  return {
    key,
    title,
    kicker: `Stage ${key}`,
    teamId,
    render(root) {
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
  {
    key: '0',
    title: 'Story',
    kicker: 'Stage 0',
    teamId: null,
    render: renderStory,
  },
  stubStage('1', 'Budget race', 1),
  stubStage('2', 'Retry storm', 5),
  stubStage('3', 'Card testing', 2),
  stubStage('4', 'Webhook outage', 4),
  stubStage('5', 'Swipe terminal', 5),
  stubStage('6', 'Throughput', 3),
];
