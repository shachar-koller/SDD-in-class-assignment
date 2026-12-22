// The cart format and merge rule. These must match CartRepresentation.java; both are tested with
// src/test/resources/cart-merge-cases.json.

export function cartKey(shopper) {
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(shopper)) {
    throw new Error('A shopper name is 1 to 64 letters, digits, - or _');
  }
  return `cart:${shopper}`;
}

const byId = (a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);

function firstByNameThenPrice(a, b) {
  if (a.name !== b.name) return a.name < b.name ? a : b;
  return a.priceCents <= b.priceCents ? a : b;
}

/** Union of all items, with the larger quantity for an item that is in several carts. */
export function mergeCarts(carts) {
  const merged = new Map();
  for (const cart of carts) {
    for (const item of cart.items) {
      const other = merged.get(item.id);
      merged.set(item.id, other
        ? { ...firstByNameThenPrice(other, item), quantity: Math.max(other.quantity, item.quantity) }
        : item);
    }
  }
  return { items: [...merged.values()].sort(byId) };
}

/** Changes the quantity of an item. The item disappears when none are left. */
export function changeCart(cart, product, by) {
  const old = cart.items.find((item) => item.id === product.id);
  const quantity = (old ? old.quantity : 0) + by;
  const items = cart.items.filter((item) => item.id !== product.id);
  if (quantity > 0) {
    items.push({ id: product.id, name: product.name, priceCents: product.priceCents, quantity });
  }
  return { items: items.sort(byId) };
}
