package dynamo.node;

import com.fasterxml.jackson.annotation.JsonIgnore;

/** One entry of the membership table. */
public record Member(String nodeId, String address, int virtualNodes, Status status, long incarnation, long version) {
    /** JOINING and LEAVING nodes are still copying data; see {@link RangeTransfer}. */
    public enum Status { JOINING, ACTIVE, LEAVING, REMOVED }

    public Member {
        if (nodeId == null || !nodeId.matches("node[0-9]+")) {
            throw new IllegalArgumentException("A node ID looks like node1");
        }
        if (address == null || !address.matches("[A-Za-z0-9.-]+:[0-9]{1,5}")) {
            throw new IllegalArgumentException("An address looks like host:port");
        }
    }

    public Member withStatus(Status newStatus) {
        return new Member(nodeId, address, virtualNodes, newStatus, incarnation, version + 1);
    }

    /** True while the node still serves its key ranges. */
    @JsonIgnore
    public boolean isServing() {
        return status == Status.ACTIVE || status == Status.LEAVING;
    }

    public boolean isNewerThan(Member other) {
        if (other == null) return true;
        if (incarnation != other.incarnation) return incarnation > other.incarnation;
        if (version != other.version) return version > other.version;
        return status.compareTo(other.status) > 0;
    }
}
