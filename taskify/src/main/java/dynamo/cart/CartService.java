package dynamo.cart;

import dynamo.client.DynamoClient;
import dynamo.client.DynamoClient.Result;
import dynamo.client.DynamoClient.Status;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** The shopping cart application: read the latest cart, change it, and write the whole cart back. */
public final class CartService {
    /**
     * @param merged  true if concurrent versions were found and combined
     * @param partial true if too few replicas answered the read, so the cart may be incomplete for now
     * @param result  the last answer from the store
     */
    public record CartResult(CartRepresentation cart, boolean merged, boolean partial, Result result) {}

    /** The store could not carry out the operation. */
    public static final class CartException extends IOException {
        public final Result result;

        CartException(String message, Result result) {
            super(message);
            this.result = result;
        }
    }

    private final DynamoClient client;

    public CartService(DynamoClient client) {
        this.client = client;
    }

    /** Returns the cart. If there are concurrent versions, merges them and writes the merged cart back. */
    public CartResult show(String shopper) throws IOException {
        Result read = client.get(CartRepresentation.keyFor(shopper));
        if (!read.ok() && read.status() != Status.NOT_FOUND) throw failed("read", read);
        CartRepresentation cart = merge(read);
        if (read.values().size() <= 1) return new CartResult(cart, false, false, read);
        Result written = client.put(CartRepresentation.keyFor(shopper), cart.toBytes(), read.context());
        // The shopper still sees the merged cart if this fails. The next read merges again.
        return new CartResult(cart, true, false, written.ok() ? written : read);
    }

    /**
     * Adds an item. This works even when the read reaches too few replicas: the write then becomes a
     * concurrent version of anything that was missed, and a later read merges the two.
     */
    public CartResult add(String shopper, ItemForSale product, int quantity) throws IOException {
        if (quantity < 1) throw new IllegalArgumentException("The quantity must be at least 1");
        Result read = client.get(CartRepresentation.keyFor(shopper));
        boolean partial = !read.ok() && read.status() != Status.NOT_FOUND;
        return write(shopper, read, merge(read).change(product, quantity), partial);
    }

    /** Removes an item completely. */
    public CartResult remove(String shopper, String itemId) throws IOException {
        Result read = client.get(CartRepresentation.keyFor(shopper));
        if (!read.ok() && read.status() != Status.NOT_FOUND) throw failed("read", read);
        CartRepresentation cart = merge(read);
        List<ItemForSale> kept = cart.items().stream().filter(item -> !item.id().equals(itemId)).toList();
        if (kept.size() == cart.items().size()) throw new IllegalArgumentException("The cart does not contain " + itemId);
        return write(shopper, read, new CartRepresentation(kept), false);
    }

    private CartResult write(String shopper, Result read, CartRepresentation cart, boolean partial) throws IOException {
        Result written = client.put(CartRepresentation.keyFor(shopper), cart.toBytes(), read.context());
        if (!written.ok()) throw failed("saved", written);
        return new CartResult(cart, read.values().size() > 1, partial, written);
    }

    private static CartRepresentation merge(Result read) throws IOException {
        List<CartRepresentation> carts = new ArrayList<>();
        for (byte[] value : read.values()) carts.add(CartRepresentation.fromBytes(value));
        return CartRepresentation.merge(carts);
    }

    private static CartException failed(String action, Result result) {
        return new CartException("The cart could not be " + action + ". " + result.message(), result);
    }
}
