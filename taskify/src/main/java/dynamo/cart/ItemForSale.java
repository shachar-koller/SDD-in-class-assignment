package dynamo.cart;

/** One product in a cart. */
public record ItemForSale(String id, String name, long priceCents, int quantity) {
    public ItemForSale {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("An item needs an ID");
        if (name == null || name.isBlank()) throw new IllegalArgumentException("An item needs a name");
        if (priceCents < 0) throw new IllegalArgumentException("A price cannot be negative");
        if (quantity < 1) throw new IllegalArgumentException("A quantity must be at least 1");
    }

    public ItemForSale withQuantity(int newQuantity) {
        return new ItemForSale(id, name, priceCents, newQuantity);
    }
}
