// Small helpers for building pages. Text is always set as text, never as HTML.

export const $ = (selector) => document.querySelector(selector);

export function h(tag, properties = {}, ...children) {
  const svg = ['svg', 'g', 'line', 'path', 'circle', 'text', 'title', 'rect'].includes(tag) && properties.svg !== false;
  const element = svg ? document.createElementNS('http://www.w3.org/2000/svg', tag) : document.createElement(tag);
  for (const [name, value] of Object.entries(properties)) {
    if (value === null || value === undefined || value === false || name === 'svg') continue;
    if (name.startsWith('on')) element.addEventListener(name.slice(2), value);
    else if (name === 'value' || name === 'checked') element[name] = value;
    else element.setAttribute(name, value === true ? '' : value);
  }
  element.append(...children.flat().filter((c) => c !== null && c !== undefined && c !== false));
  return element;
}

export const fill = (target, ...children) => (typeof target === 'string' ? $(target) : target).replaceChildren(...children.flat());

const HEALTH = {
  ALIVE: ['good', '●', 'Alive'],
  SUSPECT: ['warning', '▲', 'Suspect'],
  RECOVERING: ['serious', '◐', 'Recovering'],
  UNREACHABLE: ['critical', '✕', 'Unreachable'],
};

/** A health state as icon, word and colour, so that colour is never the only sign. */
export function health(state) {
  const [level, icon, label] = HEALTH[state] ?? ['none', '○', state ?? 'Unknown'];
  return h('span', { class: `health ${level}` }, h('span', { class: 'icon', 'aria-hidden': 'true' }, icon), ` ${label}`);
}

export const nodeName = (id) => h('span', { class: 'node-name' }, h('span', { class: 'swatch', style: `background: var(--${id})` }), id);

export const time = (iso) => new Date(iso).toLocaleTimeString();
export const money = (cents) => `$${(cents / 100).toFixed(2)}`;

/** Runs an action from a button: blocks double clicks and shows the outcome. */
export async function act(button, message, action) {
  button.disabled = true;
  try {
    const text = await action();
    say(message, text ?? 'Done.', 'ok');
  } catch (e) {
    say(message, e.message, 'error');
  } finally {
    button.disabled = false;
  }
}

export function say(target, text, kind) {
  const element = $(target);
  element.textContent = text;
  element.className = `message ${kind}`;
}

/** How the others see each node: the most common opinion among nodes that answer. */
export function opinions(statuses) {
  const seen = {};
  for (const [observer, status] of Object.entries(statuses)) {
    for (const [peer, { state }] of Object.entries(status.health)) {
      if (peer !== observer) (seen[peer] ??= []).push(state);
    }
  }
  return Object.fromEntries(Object.entries(seen).map(([peer, states]) => [
    peer, states.sort((a, b) => states.filter((s) => s === b).length - states.filter((s) => s === a).length)[0],
  ]));
}
