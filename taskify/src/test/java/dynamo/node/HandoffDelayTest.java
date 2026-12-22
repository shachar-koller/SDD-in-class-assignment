package dynamo.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class HandoffDelayTest {
    @Test
    void delaysGrowToTenSeconds() {
        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 10_000L, 10_000L),
                IntStream.range(0, 6).mapToObj(HintedHandoff::delayAfter).toList());
        assertEquals(10_000, HintedHandoff.delayAfter(1000));
    }
}
