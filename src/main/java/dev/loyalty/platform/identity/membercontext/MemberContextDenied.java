package dev.loyalty.platform.identity.membercontext;

public final class MemberContextDenied extends RuntimeException {

    public MemberContextDenied() {
        super("Member context denied");
    }
}
