package dev.loyalty.platform.shared;

public final class DomainFailure extends RuntimeException {

    private final int httpStatus;
    private final String code;

    public DomainFailure(int httpStatus, String code, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String code() {
        return code;
    }

    public static DomainFailure of(int httpStatus, String code, String message) {
        return new DomainFailure(httpStatus, code, message);
    }
}
