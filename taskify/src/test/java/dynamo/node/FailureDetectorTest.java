package dynamo.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dynamo.node.FailureDetector.State;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class FailureDetectorTest {
    private final AtomicLong now = new AtomicLong();
    private final FailureDetector detector =
            new FailureDetector(() -> ClusterConfig.DEFAULT, now::get, new EventLog("node1", false));

    private void miss(int times) {
        for (int i = 0; i < times; i++) {
            now.addAndGet(1000);
            detector.heartbeatMissed("node2");
        }
    }

    private void answer(int times, long latency) {
        for (int i = 0; i < times; i++) {
            now.addAndGet(1000);
            detector.heartbeatAnswered("node2", latency);
        }
    }

    @Test
    void goesThroughEveryStateAndBack() {
        List<String> recovered = new ArrayList<>();
        detector.onRecovery(recovered::add);
        answer(1, 5);
        miss(2);
        assertEquals(State.ALIVE, detector.stateOf("node2"));
        miss(1);
        assertEquals(State.SUSPECT, detector.stateOf("node2"));
        assertTrue(detector.isReachable("node2"), "A suspect is still tried");
        miss(2);
        assertEquals(State.UNREACHABLE, detector.stateOf("node2"));
        assertFalse(detector.isReachable("node2"));
        answer(1, 5);
        assertEquals(State.RECOVERING, detector.stateOf("node2"));
        assertEquals(List.of("node2"), recovered);
        answer(1, 5);
        assertEquals(State.RECOVERING, detector.stateOf("node2"));
        answer(1, 5);
        assertEquals(State.ALIVE, detector.stateOf("node2"));
    }

    @Test
    void slowRepliesMakeASuspectButNotAnUnreachablePeer() {
        answer(10, 800);
        assertEquals(State.SUSPECT, detector.stateOf("node2"));
        answer(1, 5);
        assertEquals(State.ALIVE, detector.stateOf("node2"));
    }

    @Test
    void aSilentRecoveringPeerBecomesUnreachableAgain() {
        miss(5);
        answer(1, 5);
        miss(5);
        assertEquals(State.UNREACHABLE, detector.stateOf("node2"));
    }
}
