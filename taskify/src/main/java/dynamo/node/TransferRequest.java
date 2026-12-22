package dynamo.node;

import dynamo.core.Version;
import java.util.List;
import java.util.Map;

/**
 * Moves key records between nodes for hint delivery, repair and handover.
 *
 * @param records versions the receiver should merge into its own
 * @param want    keys whose versions the receiver should send back
 * @param joiner  set by a joining node to ask for every key it will own, one page at a time
 * @param after   the last key of the previous page, or null for the first page
 */
public record TransferRequest(Map<String, List<Version>> records, List<String> want, String joiner, String after) {
    static TransferRequest push(Map<String, List<Version>> records) {
        return new TransferRequest(records, List.of(), null, null);
    }

    static TransferRequest swap(Map<String, List<Version>> records, List<String> want) {
        return new TransferRequest(records, want, null, null);
    }

    static TransferRequest page(String joiner, String after) {
        return new TransferRequest(Map.of(), List.of(), joiner, after);
    }
}
