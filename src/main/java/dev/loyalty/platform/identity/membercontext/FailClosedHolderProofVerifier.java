package dev.loyalty.platform.identity.membercontext;

/**
 * Production holder-proof check stays closed. A customer QR presentation identifies
 * a membership to staff and is not a holder proof, a purchase authorization, or a
 * substitute for this verifier. Staff-attested purchases use their own authorization
 * row and do not turn this check into a success.
 */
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
