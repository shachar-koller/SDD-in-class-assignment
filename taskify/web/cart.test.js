// Run with: node --test web/*.test.js
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { cartKey, changeCart, mergeCarts } from './cart.js';

const cases = JSON.parse(readFileSync(new URL('../src/test/resources/cart-merge-cases.json', import.meta.url)));

for (const { name, carts, merged } of cases) {
  test(`merge: ${name}`, () => {
    assert.deepEqual(mergeCarts(carts), merged);
    assert.deepEqual(mergeCarts([...carts].reverse()), merged);
  });
}

test('quantities change and empty items disappear', () => {
  const book = { id: 'book', name: 'Book', priceCents: 1299, picture: 'x' };
  const cart = changeCart(changeCart({ items: [] }, book, 1), book, 2);
  assert.equal(JSON.stringify(cart), '{"items":[{"id":"book","name":"Book","priceCents":1299,"quantity":3}]}');
  assert.deepEqual(changeCart(cart, book, -3), { items: [] });
});

test('shopper names are checked', () => {
  assert.equal(cartKey('alice'), 'cart:alice');
  assert.throws(() => cartKey('a b'));
});
