import * as api from './api.js';
import { cartKey, changeCart, mergeCarts } from './cart.js';
import { $, fill, h, money, say } from './dom.js';
import { startFailures } from './failures.js';

let shopper = 'alice';
let products = [];

/** The nodes this shopper can reach, or undefined for all of them. */
function through() {
  const choice = $('#through').value;
  return choice ? choice.split(',') : undefined;
}

const parse = (versions) => (versions ?? []).map((v) => JSON.parse(api.fromBase64(v.value)));

// ---- Shopping: read the latest cart, change it, write the whole cart back ----

async function change(product, by) {
  setBusy(true);
  const key = cartKey(shopper);
  const read = await api.get(key, through());
  const partial = !['ok', 'not_found'].includes(read.status);
  const siblings = parse(read.body?.versions);
  if (partial && by < 0) {
    note(['Not changed', 'critical'], 'The cart could not be read completely, so nothing was removed.', read);
    setBusy(false);
    return;
  }
  // An add continues even after an incomplete read. Anything missed is merged later.
  const cart = changeCart(mergeCarts(siblings), product, by);
  const write = await api.put(key, JSON.stringify(cart), read.body?.context ?? null, through());
  if (write.status === 'ok') {
    drawCart(cart);
    const tags = [[by > 0 ? 'Added' : 'Removed', 'good']];
    let text = product.name + '.';
    if (siblings.length > 1) { tags.push(['Merged', 'serious']); text += ` ${siblings.length} concurrent carts were combined.`; }
    if (partial) { tags.push(['Incomplete read', 'warning']); text += ' Too few replicas answered, so older items may be missing until nodes recover.'; }
    if (write.body.hintedFor.length) tags.push(['Hinted write', 'warning']);
    note(tags, text, write);
  } else {
    const unknown = write.status === 'outcome_unknown';
    note([[unknown ? 'Outcome unknown' : 'Failed', 'critical']],
      unknown ? 'The change may or may not have been saved. Read the cart again to check.' : (write.body?.message ?? 'No node could be reached.'), write);
  }
  setBusy(false);
}

async function readCart() {
  setBusy(true);
  const key = cartKey(shopper);
  const read = await api.get(key, through());
  const siblings = parse(read.body?.versions);
  if (!['ok', 'not_found'].includes(read.status)) {
    note([['Read failed', 'critical']], read.body?.message ?? 'No node could be reached.', read);
  } else if (siblings.length > 1) {
    const cart = mergeCarts(siblings);
    drawCart(cart);
    note([['Siblings found', 'serious'], ['Merged', 'serious']],
      `${siblings.length} concurrent carts: ${siblings.map((c) => c.items.map((i) => i.name).join(' + ') || 'empty').join(' and ')}. The merged cart was written back.`, read);
    await api.put(key, JSON.stringify(cart), read.body.context, through());
  } else {
    drawCart(siblings[0] ?? { items: [] });
    note([['Read', 'good']], siblings.length ? 'One version of the cart.' : 'This shopper has no cart yet.', read);
  }
  setBusy(false);
}

// ---- Drawing ----

function setBusy(busy) {
  document.querySelectorAll('#products button, #cart button, #reload').forEach((b) => { b.disabled = busy; });
}

function drawCart(cart) {
  $('#cart-title').textContent = `Cart of ${shopper}`;
  const total = cart.items.reduce((sum, i) => sum + i.priceCents * i.quantity, 0);
  fill('#cart', cart.items.length === 0 ? h('p', { class: 'muted' }, 'The cart is empty.') : [
    ...cart.items.map((item) => h('div', { class: 'cart-line' },
      h('span', {}, `${item.quantity} × ${item.name}`), h('span', {}, money(item.priceCents * item.quantity)),
      h('button', { 'aria-label': `Remove one ${item.name}`, onclick: () => change(item, -1) }, 'Remove'))),
    h('div', { class: 'cart-line' }, h('strong', {}, 'Total'), h('strong', {}, money(total)), h('span')),
  ]);
}

/** Adds a line to the list of what happened, including which nodes were involved. */
function note(tags, text, result) {
  if (typeof tags[0] === 'string') tags = [tags];
  const served = result.body?.servedBy;
  const hints = result.body?.hintedFor ?? [];
  $('#feed').prepend(h('li', {},
    h('div', {}, tags.map(([label, level]) => h('span', { class: `tag ${level}` }, label)), text),
    served && h('div', { class: 'muted' }, `Received by ${served.receivedBy}, coordinated by ${served.coordinator}, `
      + `${served.replicas.length ? `answered by ${served.replicas.join(', ')}` : 'no replica answered'}${result.attempts > 1 ? `, after ${result.attempts} attempts` : ''}.`),
    hints.map((hint) => h('div', { class: 'warning' }, `▲ ${hint.heldBy} holds this write for ${hint.target}.`))));
  while ($('#feed').children.length > 50) $('#feed').lastChild.remove();
}

// ---- Start ----

$('#shopper-form').addEventListener('submit', (event) => {
  event.preventDefault();
  try {
    cartKey(event.target.shopper.value);
    shopper = event.target.shopper.value;
    say('#cart-message', '', '');
    readCart();
  } catch (e) {
    say('#cart-message', e.message, 'error');
  }
});
$('#reload').addEventListener('click', readCart);

await api.loadDefaults();
products = (await (await fetch('products.json')).json()).products;
fill('#products', products.map((p) => h('div', { class: 'product' }, h('div', { class: 'picture', 'aria-hidden': 'true' }, p.picture),
  h('div', {}, p.name), h('div', { class: 'muted' }, money(p.priceCents)), h('button', { class: 'primary', onclick: () => change(p, 1) }, 'Add to cart'))));
startFailures(() => cartKey(shopper), note);
readCart();
