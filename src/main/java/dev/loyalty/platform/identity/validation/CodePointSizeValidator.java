package dev.loyalty.platform.identity.validation;

import dev.loyalty.platform.identity.domain.StaffCredentials;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class CodePointSizeValidator implements ConstraintValidator<CodePointSize, String> {

    private int min;
    private int max;

    @Override
    public void initialize(CodePointSize constraint) {
        this.min = constraint.min();
        this.max = constraint.max();
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        int codePoints = StaffCredentials.passwordCodePoints(value);
        return codePoints >= min && codePoints <= max;
    }
}
