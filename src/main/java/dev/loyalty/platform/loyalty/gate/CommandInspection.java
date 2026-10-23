package dev.loyalty.platform.loyalty.gate;

import dev.loyalty.platform.loyalty.program.ResolvedProgram;

/**
 * Facts read inside the caller transaction. This is not a stored grant:
 * a later purchase must lock and read the same rows again in its own write transaction.
 */
public record CommandInspection(ResolvedProgram program, String scope, byte[] requestHash) {

    public CommandInspection {
        requestHash = requestHash.clone();
    }
}
