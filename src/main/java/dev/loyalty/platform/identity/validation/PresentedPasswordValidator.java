package dev.loyalty.platform.identity.validation;

import dev.loyalty.platform.identity.domain.StaffCredentials;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class PresentedPasswordValidator implements ConstraintValidator<PresentedPassword, String> {

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        return StaffCredentials.isAcceptableLoginPassword(value);
    }
}
