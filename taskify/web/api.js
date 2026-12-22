// Talks to the cluster: gets and puts with retries, operator requests, and connection settings.

const store = window.localStorage;
const session = window.sessionStorage;
const TIMEOUT_MS = 3000;
const ATTEMPT_TIMEOUT_MS = 1400;

// {n} stands for the node number, so one line describes every node.
const defaults = { nodes: 'http://localhost:808{n}', control: 'http://localhost:8090' };
let memberNumbers = [1, 2, 3, 4, 5];

/** The control service knows which ports the local cluster uses. The hosted page falls back to the defaults. */
export async function loadDefaults() {
  try {
    const response = await fetch('cluster.json');
    if (response.ok) {
      defaults.nodes = `http://localhost:${(await response.json()).nodePortPrefix}{n}`;
      defaults.control = location.origin;
    }
  } catch { /* Not served by the control service. */ }
}

export const connection = () => ({
  nodes: store.getItem('nodes') || defaults.nodes,
  control: store.getItem('control') || defaults.control,
});

export function saveConnection(nodes, control) {
  for (const url of [nodes.replace('{n}', '1'), control]) {
    if (!/^https?:$/.test(new URL(url).protocol)) throw new Error('An address starts with http:// or https://');
  }
  if (!nodes.includes('{n}')) throw new Error('The node address needs {n} where the node number goes');
  store.setItem('nodes', nodes.replace(/\/+$/, ''));
  store.setItem('control', control.replace(/\/+$/, ''));
}

export function resetConnection() {
  store.removeItem('nodes');
  store.removeItem('control');
}

export const nodeUrl = (id) => connection().nodes.replace('{n}', id.replace('node', ''));
export const nodeIds = () => memberNumbers.map((n) => `node${n}`);

/** Remembers which nodes exist, so that requests also reach nodes that were added later. */
export function setMembers(ids) {
  if (ids.length) memberNumbers = ids.map((id) => Number(id.replace('node', ''))).sort((a, b) => a - b);
}

// ---- Login ----

export const isLoggedIn = () => session.getItem('login') !== null;
export const userName = () => session.getItem('user');
export const logOut = () => { session.removeItem('login'); session.removeItem('user'); };

export async function logIn(user, password) {
  const login = `Basic ${toBase64(`${user}:${password}`)}`;
  let refused = false;
  for (const url of [connection().control + '/control/audit', ...nodeIds().map((id) => nodeUrl(id) + '/admin/status')]) {
    try {
      const response = await fetch(url, { headers: { Authorization: login }, signal: AbortSignal.timeout(2000) });
      if (response.ok) {
        session.setItem('login', login);
        session.setItem('user', user);
        return;
      }
      refused ||= response.status === 401;
    } catch { /* Try the next one. */ }
  }
  throw new Error(refused ? 'Wrong username or password'
    : 'The cluster is not answering. Check the addresses under "Connection", and allow local network access if the browser asks.');
}

// ---- Operator requests ----

export async function operator(method, url, body) {
  let response;
  try {
    response = await fetch(url, {
      method,
      headers: { Authorization: session.getItem('login') ?? '', ...(body && { 'Content-Type': 'application/json' }) },
      body: body && JSON.stringify(body),
      signal: AbortSignal.timeout(method === 'GET' ? 2500 : 30000),
    });
  } catch {
    throw new Error(`No answer from ${url}`);
  }
  const answer = await response.json();
  if (response.status === 207) throw new Error(`Only partly done. These nodes failed: ${answer.failed.join(', ')}`);
  if (!response.ok) throw new Error(answer.message ?? `Error ${response.status}`);
  return answer;
}

export const onNode = (id, method, path, body) => operator(method, nodeUrl(id) + path, body);
export const onControl = (method, path, body) => operator(method, connection().control + path, body);

export async function onAnyNode(method, path, body) {
  let last;
  for (const id of nodeIds()) {
    try {
      return await onNode(id, method, path, body);
    } catch (e) {
      last = e;
      if (!e.message.startsWith('No answer')) throw e;
    }
  }
  throw last;
}

/** Asks every node and leaves out those that do not answer. */
export async function onEveryNode(path, ids = nodeIds()) {
  const answers = await Promise.all(ids.map((id) => onNode(id, 'GET', path).catch(() => null)));
  return Object.fromEntries(ids.map((id, i) => [id, answers[i]]).filter(([, answer]) => answer));
}

// ---- Gets and puts ----

export function toBase64(text) {
  let binary = '';
  for (const byte of new TextEncoder().encode(text)) binary += String.fromCharCode(byte);
  return btoa(binary);
}

export function fromBase64(base64) {
  return new TextDecoder().decode(Uint8Array.from(atob(base64), (c) => c.charCodeAt(0)));
}

const avoidUntil = new Map();
let nextNode = 0;

export const get = (key, only) => send('get', key, null, only);
export const put = (key, text, context, only) => send('put', key, { value: toBase64(text), context }, only);

/**
 * Tries nodes in turn until one gives a clear answer or the time is up. Every retry has the same request
 * ID, so a write is not applied twice.
 *
 * Returns { status, body, attempts, node }, where status is ok, not_found, insufficient_replicas,
 * outcome_unknown, invalid or unreachable.
 */
async function send(operation, key, body, only) {
  const requestId = newId();
  const order = only ?? nodeIds();
  const first = nextNode++;
  const start = performance.now();
  let best = { status: 'unreachable', body: null };
  let attempts = 0;
  let tooFew = 0;

  while (performance.now() - start < TIMEOUT_MS) {
    const rotated = order.map((_, i) => order[(first + i) % order.length]);
    const healthy = rotated.filter((id) => (avoidUntil.get(id) ?? 0) <= performance.now());
    const choices = healthy.length ? healthy : rotated;
    const id = choices[attempts % choices.length];
    attempts++;
    const result = await attempt(id, key, requestId, body, attempts, TIMEOUT_MS - (performance.now() - start));
    if (!result) {
      avoidUntil.set(id, performance.now() + 2000);
      // The write may have been carried out before the connection broke.
      if (body && best.status === 'unreachable') best = { status: 'outcome_unknown', body: null };
    } else {
      if (['ok', 'not_found', 'invalid'].includes(result.status)) { best = result; break; }
      const moreVersions = (result.body.versions?.length ?? 0) > (best.body?.versions?.length ?? 0);
      if (best.status !== 'outcome_unknown' && (!best.body || moreVersions || result.status === 'outcome_unknown')) best = result;
      if (result.status === 'insufficient_replicas' && ++tooFew >= order.length) break;
    }
    if (attempts % order.length === 0) await new Promise((r) => setTimeout(r, 50));
  }
  if (best.status !== 'invalid') {
    report({ operation, success: ['ok', 'not_found'].includes(best.status), attempts, durationMs: performance.now() - start });
  }
  return { ...best, attempts };
}

async function attempt(id, key, requestId, body, number, timeLeft) {
  try {
    const response = await fetch(`${nodeUrl(id)}/kv/${encodeURIComponent(key)}`, {
      method: body ? 'PUT' : 'GET',
      headers: { 'X-Request-Id': requestId, 'X-Attempt': String(number), ...(body && { 'Content-Type': 'application/json' }) },
      body: body && JSON.stringify(body),
      signal: AbortSignal.timeout(Math.max(1, Math.min(timeLeft, ATTEMPT_TIMEOUT_MS))),
    });
    const status = { 200: 'ok', 404: 'not_found', 503: 'insufficient_replicas', 504: 'outcome_unknown', 400: 'invalid' }[response.status];
    return status ? { status, body: await response.json(), node: id } : null;
  } catch {
    return null;
  }
}

/** crypto.randomUUID needs HTTPS or localhost, so this builds the ID from random bytes instead. */
function newId() {
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  return [...b].map((x) => x.toString(16).padStart(2, '0')).join('').replace(/^(.{8})(.{4})(.{4})(.{4})/, '$1-$2-$3-$4-');
}

/** Tells the metrics how the request ended. Failures here do not matter. */
function report(outcome) {
  const id = nodeIds().find((n) => (avoidUntil.get(n) ?? 0) <= performance.now());
  if (id) {
    fetch(`${nodeUrl(id)}/client-outcomes`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify([outcome]),
    }).catch(() => {});
  }
}
