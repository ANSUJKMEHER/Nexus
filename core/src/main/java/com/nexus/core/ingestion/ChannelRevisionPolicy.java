package com.nexus.core.ingestion;

/**
 * Pure revision/tombstone decision engine for out-of-order channel events.
 * Extracted as a pure function so every permutation of CREATE / MODIFY / CANCEL is exhaustively unit-tested!
 */
public final class ChannelRevisionPolicy {
    private ChannelRevisionPolicy() {}

    public enum ExistingStatus { NONE, ACTIVE, CANCELLED }
    public enum IncomingType { CREATE, MODIFY, CANCEL }

    public enum Decision {
        APPLY_CREATE,
        APPLY_MODIFY,
        APPLY_CANCEL,
        CREATE_CANCEL_TOMBSTONE,
        IGNORE_STALE,
        IGNORE_DUPLICATE_SAME_PAYLOAD,
        FLAG_CONFLICT_SAME_REVISION
    }

    public static Decision evaluate(ExistingStatus existingStatus,
                                    long highestSeenRevision,
                                    String lastPayloadHash,
                                    IncomingType incomingType,
                                    long incomingRevision,
                                    String incomingPayloadHash) {
        if (existingStatus == ExistingStatus.NONE) {
            return incomingType == IncomingType.CANCEL
                    ? Decision.CREATE_CANCEL_TOMBSTONE
                    : Decision.APPLY_CREATE;
        }
        if (incomingRevision < highestSeenRevision) {
            return Decision.IGNORE_STALE;
        }
        if (incomingRevision == highestSeenRevision) {
            return lastPayloadHash != null && lastPayloadHash.equals(incomingPayloadHash)
                    ? Decision.IGNORE_DUPLICATE_SAME_PAYLOAD
                    : Decision.FLAG_CONFLICT_SAME_REVISION;
        }
        // incomingRevision > highestSeenRevision
        if (existingStatus == ExistingStatus.CANCELLED) {
            // CANCEL is terminal — never revive a cancelled booking from a delayed MODIFY/CREATE!
            return Decision.IGNORE_STALE;
        }
        return switch (incomingType) {
            case CANCEL -> Decision.APPLY_CANCEL;
            case CREATE, MODIFY -> Decision.APPLY_MODIFY;
        };
    }
}
