package dev.loyalty.platform.webcard;

import java.util.Optional;

public interface CustomerCardAccess {

    Optional<CustomerCardSubject> current();
}
