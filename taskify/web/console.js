import * as api from './api.js';
import { $, act, fill, h, health, nodeName, opinions, say, time } from './dom.js';
import { startMetrics, stopMetrics } from './metrics.js';

const MAIN_SETTINGS = { n: 'N (copies)', r: 'R (read)', w: 'W (write)', gossipIntervalMs: 'Gossip every (ms)', heartbeatIntervalMs: 'Heartbeat every (ms)' };
const MORE_SETTINGS = {
  suspectAfterMisses: 'Suspect after misses', unreachableAfterMs: 'Unreachable after (ms)', slowReplyMs: 'Slow reply (ms)',
  recoverAfterReplies: 'Recovered after replies', replicaTimeoutMs: 'Replica timeout (ms)', requestTimeoutMs: 'Request timeout (ms)',
  antiEntropyIntervalMs: 'Anti-entropy every (ms)', clockLimit: 'Clock entries',
};

let statuses = {};
let containers = {};
let ringFor = '';
let selectedNode = null;
let keyPosition = null;
let shownConfigVersion = null;
let timer = null;

// ---- Login and tabs ----

function show() {
  const loggedIn = api.isLoggedIn();
  $('#login').hidden = loggedIn;
  $('#tabs').hidden = !loggedIn;
  $('#logout').hidden = !loggedIn;
  $('#who').textContent = loggedIn ? api.userName() : '';
  const metrics = $('#tab-metrics').getAttribute('aria-selected') === 'true';
  $('#cluster').hidden = !loggedIn || metrics;
  $('#metrics').hidden = !loggedIn || !metrics;
  clearTimeout(timer);
  stopMetrics();
  if (!loggedIn) return;
  if (metrics) startMetrics();
  else refresh();
}

for (const tab of [$('#tab-cluster'), $('#tab-metrics')]) {
  tab.addEventListener('click', () => {
    for (const other of [$('#tab-cluster'), $('#tab-metrics')]) other.setAttribute('aria-selected', String(other === tab));
    show();
  });
}

$('#login-form').addEventListener('submit', async (event) => {
  event.preventDefault();
  const form = event.target;
  try {
    await api.logIn(form.user.value, form.password.value);
    form.reset();
    say('#login-message', '', '');
    show();
  } catch (e) {
    say('#login-message', e.message, 'error');
  }
});
$('#logout').addEventListener('click', () => { api.logOut(); show(); });

function fillConnection() {
  const form = $('#connection-form');
  form.nodes.value = api.connection().nodes;
  form.control.value = api.connection().control;
}
$('#connection-toggle').addEventListener('click', () => { $('#connection').hidden = !$('#connection').hidden; fillConnection(); });
$('#connection-form').addEventListener('submit', (event) => {
  event.preventDefault();
  try {
    api.saveConnection(event.target.nodes.value.trim(), event.target.control.value.trim());
    say('#connection-message', 'Saved.', 'ok');
  } catch (e) {
    say('#connection-message', e.message, 'error');
  }
});
$('#connection-reset').addEventListener('click', () => { api.resetConnection(); fillConnection(); });

// ---- Regular updates ----

let round = 0;

async function refresh() {
  clearTimeout(timer);
  try {
    statuses = await api.onEveryNode('/admin/status');
    containers = await api.onControl('GET', '/control/nodes').catch(() => ({}));
    const any = Object.values(statuses)[0];
    if (any) {
      const members = any.members.filter((m) => m.status !== 'REMOVED');
      api.setMembers(members.map((m) => m.nodeId));
      drawNodes(members);
      drawViews(members);
      drawSides(members);
      drawSettings(any.config);
      await drawRing(any.members);
    }
    drawBanner(any);
    if (round++ % 3 === 0) await drawHistory();
  } catch (e) {
    say('#nodes-message', e.message, 'error');
  }
  if (api.isLoggedIn() && !$('#cluster').hidden) timer = setTimeout(refresh, 1000);
}

function drawBanner(any) {
  const split = Object.entries(statuses).filter(([, s]) => s.blockedPeers.length);
  const lines = [];
  if (!any) lines.push('No node is answering. Start the cluster, or check the addresses under "Connection".');
  if (split.length) lines.push(`The cluster is split: ${split.map(([id, s]) => `${id} is cut off from ${s.blockedPeers.join(', ')}`).join('; ')}.`);
  if (any) lines.push(...any.warnings);
  $('#banner').hidden = lines.length === 0;
  fill('#banner', lines.map((line) => h('div', {}, line)));
}

function drawNodes(members) {
  const seen = opinions(statuses);
  fill('#nodes',
    h('thead', {}, h('tr', {}, ['Node', 'Seen by others as', 'Membership', 'Container', 'Keys', 'Hints held', 'Differing ranges', ''].map((t) => h('th', {}, t)))),
    h('tbody', {}, members.map((m) => {
      const s = statuses[m.nodeId];
      const hints = s ? Object.entries(s.hints) : [];
      return h('tr', {},
        h('td', {}, nodeName(m.nodeId)),
        h('td', {}, health(seen[m.nodeId])),
        h('td', {}, m.status.toLowerCase()),
        h('td', {}, containers[m.nodeId] ?? '–'),
        h('td', { class: 'number' }, s ? String(s.keys) : '–'),
        h('td', { class: 'number' }, !s ? '–' : hints.length ? hints.map(([target, n]) => `${n} for ${target}`).join(', ') : '0'),
        h('td', { class: 'number' }, s ? String(s.differingRanges) : '–'),
        h('td', {}, h('div', { class: 'row' },
          h('button', { class: 'danger', disabled: containers[m.nodeId] !== 'running', onclick: (e) => nodeAction(e.target, 'kill', m.nodeId) }, 'Kill'),
          h('button', { disabled: !['exited', 'created'].includes(containers[m.nodeId]), onclick: (e) => nodeAction(e.target, 'start', m.nodeId) }, 'Start'),
          h('button', { onclick: (e) => nodeAction(e.target, 'remove', m.nodeId) }, 'Remove'))));
    })));
}

// The table is redrawn every second, so asking for confirmation happens in the message line below it.
let confirming = null;

function nodeAction(button, action, id) {
  if (action === 'remove' && confirming !== id) {
    confirming = id;
    setTimeout(() => { confirming = null; }, 6000);
    say('#nodes-message', `${id} will leave the cluster and hand its keys to other nodes. Press Remove again to confirm.`, '');
    return;
  }
  confirming = null;
  act(button, '#nodes-message', async () => {
    if (action === 'kill') await api.onControl('POST', '/control/nodes/kill', { nodeIds: [id] });
    if (action === 'start') await api.onControl('POST', `/control/nodes/${id}/start`, {});
    if (action === 'remove') await api.onAnyNode('DELETE', `/admin/members/${id}`);
    return { kill: `Killed ${id}.`, start: `Started ${id}.`, remove: `${id} is leaving.` }[action];
  });
}

$('#add-node').addEventListener('click', (e) => act(e.target, '#nodes-message', async () => {
  const added = await api.onControl('POST', '/control/nodes/add', {});
  return `${added.nodeId} is joining and copying its keys.`;
}));

function drawViews(members) {
  const ids = members.map((m) => m.nodeId);
  const passedOn = Object.values(statuses)[0].healthViews;
  fill('#views',
    h('thead', {}, h('tr', {}, h('th', {}, 'Seen by'), ids.map((id) => h('th', {}, id)))),
    h('tbody', {}, ids.map((observer) => {
      const own = statuses[observer]?.health;
      const states = own ? Object.fromEntries(Object.entries(own).map(([p, x]) => [p, x.state])) : passedOn[observer]?.states;
      return h('tr', {}, h('td', {}, nodeName(observer), own ? '' : h('span', { class: 'muted' }, ' (last known)')),
        ids.map((peer) => h('td', {}, peer === observer ? '–' : health(states?.[peer]))));
    })));
}

// ---- Ring ----

async function drawRing(allMembers) {
  const version = JSON.stringify([allMembers.map((m) => [m.nodeId, m.version, m.incarnation]), selectedNode, keyPosition]);
  if (version === ringFor) return;
  const { positions } = await api.onAnyNode('GET', '/admin/ring');
  ringFor = version;
  const angle = (hex) => (parseInt(hex.slice(0, 12), 16) / 2 ** 48) * 2 * Math.PI - Math.PI / 2;
  const point = (a, r) => [200 + r * Math.cos(a), 200 + r * Math.sin(a)];
  const lines = Object.entries(positions).map(([position, owner]) => {
    const [x1, y1] = point(angle(position), 140);
    const [x2, y2] = point(angle(position), 172);
    const faded = selectedNode && selectedNode !== owner;
    return h('line', { x1, y1, x2, y2, stroke: faded ? 'var(--grid)' : `var(--${owner})`, 'stroke-width': 1.6 }, h('title', {}, `${owner} at ${position}`));
  });
  const marker = [];
  if (keyPosition) {
    const [x, y] = point(angle(keyPosition.position), 186);
    marker.push(h('circle', { cx: x, cy: y, r: 6, fill: 'var(--text)', stroke: 'var(--surface)', 'stroke-width': 2 }, h('title', {}, keyPosition.key)),
      h('text', { x: 200, y: 192 }, keyPosition.key.length > 26 ? keyPosition.key.slice(0, 25) + '…' : keyPosition.key),
      h('text', { x: 200, y: 212 }, keyPosition.home.join(' → ')));
  } else {
    marker.push(h('text', { x: 200, y: 204 }, `${Object.keys(positions).length} positions`));
  }
  fill('#ring', h('circle', { cx: 200, cy: 200, r: 140, fill: 'none', stroke: 'var(--border)' }), lines, marker);
  const owners = [...new Set(Object.values(positions))].sort();
  if (selectedNode && !owners.includes(selectedNode)) selectedNode = null;
  fill('#ring-legend', owners.map((id) => h('button', {
    'aria-pressed': String(selectedNode === id),
    onclick: () => { selectedNode = selectedNode === id ? null : id; drawRing(allMembers); },
  }, nodeName(id))));
}

// ---- Keys ----

$('#key-form').addEventListener('submit', async (event) => {
  event.preventDefault();
  const form = event.target;
  const key = form.key.value;
  const button = event.submitter ?? form.querySelector('button');
  await act(button, '#key-message', async () => {
    let result;
    if (button.value === 'put') {
      // Read first, so that the new value replaces what is there instead of becoming a sibling.
      const before = await api.get(key);
      result = await api.put(key, form.value.value, before.body?.context ?? null);
      if (result.status !== 'ok') throw new Error(result.body?.message ?? 'No node could be reached');
    }
    const read = await api.get(key);
    const copies = await api.onEveryNode(`/admin/keys/${encodeURIComponent(key)}`);
    const info = Object.values(copies)[0];
    if (info) keyPosition = { key, position: info.position, home: info.preferenceList };
    drawKey(read, copies);
    if (!['ok', 'not_found'].includes(read.status)) throw new Error(read.body?.message ?? 'No node could be reached');
    const served = read.body.servedBy;
    const count = read.body.versions.length;
    return `${button.value === 'put' ? 'Stored. ' : ''}${count === 0 ? 'This key has never been written.' : count === 1 ? 'One version.' : `${count} concurrent versions (siblings).`} `
      + `Received by ${served.receivedBy}, coordinated by ${served.coordinator}, answered by ${served.replicas.join(', ')}.`;
  });
});

const clockText = (clock) => Object.entries(clock).map(([actor, n]) => `${actor}=${n}`).join(' ');

function drawKey(read, copies) {
  const rows = [];
  for (const [id, info] of Object.entries(copies)) {
    for (const v of info.versions) rows.push([id, api.fromBase64(v.value), clockText(v.clock)]);
    for (const hint of info.hints) rows.push([id, `holds a hint for ${hint.target}`, '']);
  }
  fill('#key-result',
    (read.body?.versions ?? []).map((v) => h('p', {}, h('code', {}, api.fromBase64(v.value)))),
    rows.length ? h('details', {}, h('summary', {}, 'Copies on each node'), h('div', { class: 'scroll' }, h('table', {},
      h('thead', {}, h('tr', {}, ['Node', 'Value', 'Vector clock'].map((t) => h('th', {}, t)))),
      h('tbody', {}, rows.map(([id, value, clock]) => h('tr', {}, h('td', {}, nodeName(id)), h('td', {}, h('code', {}, value)), h('td', {}, h('code', {}, clock)))))))) : []);
}

// ---- Settings ----

function drawSettings(config) {
  // Redrawing only after a change keeps the operator's unsaved input.
  if (config.version === shownConfigVersion) return;
  shownConfigVersion = config.version;
  const inputs = (names) => Object.entries(names).map(([name, label]) =>
    h('label', {}, label, h('input', { type: 'number', name, value: config[name], min: 1, required: true })));
  fill('#settings-main', inputs(MAIN_SETTINGS));
  fill('#settings-more', inputs(MORE_SETTINGS));
}

$('#settings-form').addEventListener('submit', (event) => {
  event.preventDefault();
  act(event.submitter ?? event.target.querySelector('button'), '#settings-message', async () => {
    const changes = {};
    for (const input of event.target.querySelectorAll('input')) changes[input.name] = Number(input.value);
    const { warnings } = await api.onAnyNode('PUT', '/admin/config', changes);
    return ['Saved. The change reaches every node within a few seconds.', ...warnings].join(' ');
  });
});

// ---- Partitions ----

let sidesFor = '';

function drawSides(members) {
  const ids = members.map((m) => m.nodeId);
  if (ids.join() === sidesFor) return;
  sidesFor = ids.join();
  // Two nodes on the first side, so both sides can normally still accept writes.
  fill('#sides', ids.map((id, i) => h('label', {}, id, h('select', { name: id }, ['A', 'B'].map((side) =>
    h('option', { value: side, selected: side === (i < 2 ? 'A' : 'B') }, `Side ${side}`))))));
}

$('#split').addEventListener('click', (e) => act(e.target, '#split-message', async () => {
  const groups = ['A', 'B'].map((side) => [...document.querySelectorAll('#sides select')].filter((s) => s.value === side).map((s) => s.name));
  const { warnings } = await api.onControl('POST', '/control/partition', { groups });
  return ['The cluster is split.', ...warnings].join(' ');
}));
$('#heal').addEventListener('click', (e) => act(e.target, '#split-message', async () => {
  await api.onControl('POST', '/control/heal', {});
  return 'The cluster is whole again.';
}));

// ---- History ----

async function drawHistory() {
  const [logs, audits, control] = await Promise.all([
    api.onEveryNode('/admin/logs'), api.onEveryNode('/admin/audit'), api.onControl('GET', '/control/audit').catch(() => []),
  ]);
  const newest = (a, b) => (a.time < b.time ? 1 : -1);
  const events = Object.values(logs).flatMap((l) => l.events).sort(newest).slice(0, 200);
  fill('#logs', h('tbody', {}, events.map((e) => h('tr', {}, h('td', { class: 'number' }, time(e.time)), h('td', {}, nodeName(e.nodeId)),
    h('td', { class: e.level === 'WARN' ? 'warning' : '' }, `${e.level === 'WARN' ? '▲ ' : ''}${e.message}`)))));
  const entries = [...Object.values(audits).flat(), ...control].sort(newest).slice(0, 200);
  fill('#audit', h('thead', {}, h('tr', {}, ['Time', 'User', 'Action', 'Details', 'Result', 'Recorded by'].map((t) => h('th', {}, t)))),
    h('tbody', {}, entries.map((e) => h('tr', {}, [time(e.time), e.user, e.action].map((t) => h('td', {}, t)),
      h('td', {}, h('code', {}, JSON.stringify(e.parameters))), h('td', {}, e.result), h('td', {}, e.recordedBy)))));
}

await api.loadDefaults();
show();
