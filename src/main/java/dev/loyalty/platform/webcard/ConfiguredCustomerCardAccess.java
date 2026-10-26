package dev.loyalty.platform.webcard;

import java.util.Optional;

/**
 * Configured organization and membership ids are not a customer session.
 * Outside the local synthetic fixture the card stays closed.
 */
public final class ConfiguredCustomerCardAccess implements CustomerCardAccess {

    @Override
    public Optional<CustomerCardSubject> current() {
        return Optional.empty();
    }
}
