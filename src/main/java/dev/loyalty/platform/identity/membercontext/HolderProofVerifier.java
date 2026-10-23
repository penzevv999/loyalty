package dev.loyalty.platform.identity.membercontext;

public interface HolderProofVerifier {

    boolean verifies(ProofCheck check);
}
