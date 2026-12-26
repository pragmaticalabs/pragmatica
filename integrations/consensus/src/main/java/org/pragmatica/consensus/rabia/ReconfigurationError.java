package org.pragmatica.consensus.rabia;

import org.pragmatica.lang.Cause;


public enum ReconfigurationError implements Cause {
    STATE_TRANSFER_TOO_LARGE("State cannot be transferred within the bounded transport frame; reduce state or provision a supported transfer mechanism"),
    PARTICIPATION_ALREADY_STARTED("Participation role is immutable once consensus startup or message handling begins"),
    NOT_PASSIVE_CLIENT("Core routing directory updates require a passive client and must exclude self"),
    NOT_ACTIVE("Only an active voter can propose an electorate change"),
    UNKNOWN_VOTER("The target electorate contains an unadmitted or non-core identity"),
    INSUFFICIENT_RETAINED_VOTERS("A reconfiguration must retain a majority of the target electorate from the current one"),
    MORE_THAN_ONE_VOTER_CHANGED("A reconfiguration must add or remove exactly one voter"),
    BOOTSTRAP_ALREADY_STARTED("Bootstrap electorate cannot change after it has been resolved or synchronization has started"),
    AUTHORITY_PERSISTENCE_UNSUPPORTED("Persistence cannot store the voter configuration with the application state"),
    INCOMPATIBLE_EPOCH("Voter configuration is malformed or does not match the current epoch"),
    SUPERSEDED("A different electorate change won the consensus slot");
    private final String message;
    ReconfigurationError(String message) {
        this.message = message;
    }
    @Override
    public String message() {
        return message;
    }
}
