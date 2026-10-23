package dev.loyalty.platform.identity.membercontext;

public final class FailClosedHolderProofVerifier implements HolderProofVerifier {

    @Override
    public boolean verifies(ProofCheck check) {
        return false;
    }

    @Override
    public String toString() {
        return "FailClosedHolderProofVerifier";
    }
}
