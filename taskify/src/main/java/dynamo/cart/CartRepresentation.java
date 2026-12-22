package dynamo.cart;

import dynamo.core.Json;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/** A shopping cart: the value stored under {@code cart:<shopper>}. {@code web/cart.js} must match it. */
public record CartRepresentation(List<ItemForSale> items) {
    public static final CartRepresentation EMPTY = new CartRepresentation(List.of());

    private static final Comparator<ItemForSale> BY_NAME_THEN_PRICE =
            Comparator.comparing(ItemForSale::name).thenComparingLong(ItemForSale::priceCents);

    public CartRepresentation {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static String keyFor(String shopper) {
        if (!shopper.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("A shopper name is 1 to 64 letters, digits, - or _");
        }
        return "cart:" + shopper;
    }

    public static CartRepresentation fromBytes(byte[] json) throws IOException {
        return Json.read(json, CartRepresentation.class);
    }

    public byte[] toBytes() {
        return Json.bytes(this);
    }

    /**
     * Semantic reconciliation: the union of all items, with the larger quantity for an item that is in
     * several carts. Nothing that was added is lost, but a removed item can reappear.
     */
    public static CartRepresentation merge(Collection<CartRepresentation> carts) {
        TreeMap<String, ItemForSale> merged = new TreeMap<>();
        for (CartRepresentation cart : carts) {
            for (ItemForSale item : cart.items()) {
                merged.merge(item.id(), item, (a, b) -> {
                    // Any fixed rule will do, as long as every client picks the same name and price.
                    ItemForSale first = BY_NAME_THEN_PRICE.compare(a, b) <= 0 ? a : b;
                    return first.withQuantity(Math.max(a.quantity(), b.quantity()));
                });
            }
        }
        return new CartRepresentation(List.copyOf(merged.values()));
    }

    /** Changes the quantity of an item. The item disappears when none are left. */
    public CartRepresentation change(ItemForSale product, int by) {
        List<ItemForSale> updated = new ArrayList<>();
        int quantity = by;
        for (ItemForSale item : items) {
            if (item.id().equals(product.id())) quantity += item.quantity();
            else updated.add(item);
        }
        if (quantity > 0) updated.add(product.withQuantity(quantity));
        updated.sort(Comparator.comparing(ItemForSale::id));
        return new CartRepresentation(updated);
    }
}
