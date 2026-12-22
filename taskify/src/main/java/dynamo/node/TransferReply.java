package dynamo.node;

import dynamo.core.Version;
import java.util.List;
import java.util.Map;

/** @param next last key of this page if there may be more, otherwise null */
public record TransferReply(Map<String, List<Version>> records, String next) {}
