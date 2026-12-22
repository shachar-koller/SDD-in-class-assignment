// The panel for killing nodes, splitting the cluster and damaging data.
import * as api from './api.js';
import { $, act, fill, h, health, nodeName, opinions, say } from './dom.js';

let cartKeyNow;
let note;
let statuses = {};
const selected = new Set();
let shownNodes = '';
let lastHints = 0;

export function startFailures(getCartKey, addNote) {
  cartKeyNow = getCartKey;
  note = addNote;
  drawChoices(api.nodeIds());
  refresh();
}

$('#login-form').addEventListener('submit', async (event) => {
  event.preventDefault();
  try {
    await api.logIn(event.target.user.value, event.target.password.value);
    event.target.reset();
    say('#failure-message', '', '');
    refresh();
  } catch (e) {
    say('#failure-message', e.message, 'error');
  }
});

let timer = null;

async function refresh() {
  clearTimeout(timer);
  const loggedIn = api.isLoggedIn();
  $('#login-form').hidden = loggedIn;
  $('#controls').hidden = !loggedIn;
  if (!loggedIn) return;
  try {
    statuses = await api.onEveryNode('/admin/status');
    const any = Object.values(statuses)[0];
    if (any) {
      const ids = any.members.filter((m) => m.status !== 'REMOVED').map((m) => m.nodeId);
      api.setMembers(ids);
      drawChoices(ids);
      drawNodes(ids, await api.onEveryNode(`/admin/keys/${encodeURIComponent(cartKeyNow())}`));
      noticeHints();
    }
  } catch (e) {
    say('#failure-message', e.message, 'error');
  }
  timer = setTimeout(refresh, 1000);
}

/** Hints are often stored just after the shopper has their answer, so changes are reported here. */
function noticeHints() {
  const hints = Object.values(statuses).flatMap((s) => Object.values(s.hints)).reduce((a, b) => a + b, 0);
  if (hints > lastHints) note([['Hint stored', 'warning']], `${hints} missed ${hints === 1 ? 'write is' : 'writes are'} being kept for a node that is down.`, {});
  if (hints === 0 && lastHints > 0) note([['Hints delivered', 'good']], 'Every missed write has reached its home node.', {});
  lastHints = hints;
}

function drawNodes(ids, copies) {
  const seen = opinions(statuses);
  const home = Object.values(copies)[0]?.preferenceList ?? [];
  const focused = document.activeElement?.dataset?.node;
  fill('#nodes',
    h('thead', {}, h('tr', {}, ['', 'Node', 'Seen by others as', 'This cart', 'Hints held', 'Cut off from'].map((t) => h('th', {}, t)))),
    h('tbody', {}, ids.map((id) => {
      const versions = copies[id]?.versions.length ?? 0;
      const place = home.indexOf(id);
      const stored = !copies[id] ? 'not answering' : versions === 0 ? 'no copy' : versions === 1 ? 'one version' : `${versions} siblings`;
      const hints = Object.entries(statuses[id]?.hints ?? {});
      return h('tr', {},
        h('td', {}, h('input', { type: 'checkbox', 'data-node': id, 'aria-label': `Select ${id}`, checked: selected.has(id),
          onchange: (e) => (e.target.checked ? selected.add(id) : selected.delete(id)) })),
        h('td', {}, nodeName(id)),
        h('td', {}, health(seen[id])),
        h('td', {}, place >= 0 ? `Home node ${place + 1}: ${stored}` : versions ? stored : '–'),
        h('td', {}, hints.length ? hints.map(([t, n]) => `${n} for ${t}`).join(', ') : '0'),
        h('td', {}, statuses[id]?.blockedPeers.join(', ') || '–'));
    })));
  if (focused) $(`#nodes [data-node="${focused}"]`)?.focus();
}

/** The split form and the "shop through" list. Two nodes on side A let both sides accept writes. */
function drawChoices(ids) {
  if (ids.join() === shownNodes) return;
  shownNodes = ids.join();
  fill('#sides', ids.map((id, i) => h('label', {}, id, h('select', { name: id, onchange: drawThrough }, ['A', 'B'].map((side) =>
    h('option', { value: side, selected: side === (i < 2 ? 'A' : 'B') }, `Side ${side}`))))));
  drawThrough();
}

function groups() {
  return ['A', 'B'].map((side) => [...document.querySelectorAll('#sides select')].filter((s) => s.value === side).map((s) => s.name));
}

function drawThrough() {
  const before = $('#through').selectedIndex;
  const [a, b] = groups();
  const ids = [...a, ...b].sort();
  fill('#through', h('option', { value: '' }, 'any node'),
    a.length ? h('option', { value: a.join() }, `side A (${a.join(', ')})`) : [],
    b.length ? h('option', { value: b.join() }, `side B (${b.join(', ')})`) : [],
    ids.map((id) => h('option', { value: id }, `only ${id}`)));
  $('#through').selectedIndex = Math.max(0, before);
}

function chosen() {
  if (selected.size === 0) throw new Error('Select at least one node in the table first.');
  return [...selected].sort();
}

const button = (id, action) => $(id).addEventListener('click', (e) => act(e.target, '#failure-message', action));

button('#kill', async () => {
  const ids = chosen();
  await api.onControl('POST', '/control/nodes/kill', { nodeIds: ids });
  return `Killed ${ids.join(', ')}. Now add something to the cart.`;
});
button('#start', async () => {
  const ids = chosen();
  for (const id of ids) await api.onControl('POST', `/control/nodes/${id}/start`, {});
  return `Restarted ${ids.join(', ')}. Watch the hints being delivered.`;
});
button('#corrupt', async () => {
  const ids = chosen();
  for (const id of ids) await api.onNode(id, 'POST', '/admin/faults/corrupt', { key: cartKeyNow() });
  return `Damaged the copy on ${ids.join(', ')}. Read the cart again: the bad copy is ignored and repaired.`;
});
button('#split', async () => {
  const { warnings } = await api.onControl('POST', '/control/partition', { groups: groups() });
  return ['The cluster is split. Use "Shop through" to add an item on each side, then heal.', ...warnings].join(' ');
});
button('#heal', async () => {
  await api.onControl('POST', '/control/heal', {});
  return 'The cluster is whole again. Read the cart to see both sides merged.';
});
