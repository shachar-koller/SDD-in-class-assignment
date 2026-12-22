package dynamo.cart;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import dynamo.core.Json;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class CartServiceTest {
    private static final ItemForSale BOOK = new ItemForSale("book", "Book", 1299, 1);

    /** The store page's own merge is tested with the same file; see web/cart.test.js. */
    @Test
    void mergesTheSharedExamplesInEitherOrder() throws IOException {
        JsonNode cases = Json.MAPPER.readTree(getClass().getResourceAsStream("/cart-merge-cases.json"));
        for (JsonNode example : cases) {
            List<CartRepresentation> carts = new ArrayList<>();
            for (JsonNode cart : example.path("carts")) carts.add(Json.MAPPER.treeToValue(cart, CartRepresentation.class));
            CartRepresentation expected = Json.MAPPER.treeToValue(example.path("merged"), CartRepresentation.class);
            assertEquals(expected, CartRepresentation.merge(carts), example.path("name").asText());
            Collections.reverse(carts);
            assertEquals(expected, CartRepresentation.merge(carts), example.path("name").asText() + ", reversed");
        }
    }

    @Test
    void changesQuantitiesAndDropsEmptyItems() {
        CartRepresentation cart = CartRepresentation.EMPTY.change(BOOK, 1).change(BOOK, 2);
        assertEquals(3, cart.items().get(0).quantity());
        assertEquals(List.of(), cart.change(BOOK, -3).items());
    }

    @Test
    void keepsItsFormat() throws IOException {
        CartRepresentation cart = CartRepresentation.EMPTY.change(BOOK, 1);
        assertEquals("{\"items\":[{\"id\":\"book\",\"name\":\"Book\",\"priceCents\":1299,\"quantity\":1}]}",
                new String(cart.toBytes()));
        assertEquals(cart, CartRepresentation.fromBytes(cart.toBytes()));
        assertEquals("cart:alice", CartRepresentation.keyFor("alice"));
    }

    @Test
    void refusesBadInput() {
        assertThrows(IllegalArgumentException.class, () -> CartRepresentation.keyFor("a b"));
        assertThrows(IllegalArgumentException.class, () -> new ItemForSale("", "x", 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ItemForSale("a", " ", 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ItemForSale("a", "x", -1, 1));
        assertThrows(IllegalArgumentException.class, () -> new ItemForSale("a", "x", 1, 0));
    }
}
