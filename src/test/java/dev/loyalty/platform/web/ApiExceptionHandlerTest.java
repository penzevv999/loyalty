package dev.loyalty.platform.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void parameterConversionIs400AndAnUnexpectedFailureStays500() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        var invalid = handler.typeMismatch(request);
        var unexpected = handler.unexpected(request);
        var validation = handler.validation(request);

        assertThat(invalid.getStatusCode().value()).isEqualTo(400);
        assertThat(invalid.getBody().code()).isEqualTo("BAD_REQUEST");
        assertThat(invalid.getBody().message()).isEqualTo("Request validation failed");
        assertThat(invalid.getBody().traceId()).isNotBlank();
        assertThat(unexpected.getStatusCode().value()).isEqualTo(500);
        assertThat(unexpected.getBody().code()).isEqualTo("INTERNAL_ERROR");
        assertThat(unexpected.getBody().message()).isEqualTo("Request failed");
        assertThat(validation.getStatusCode().value()).isEqualTo(422);
    }
}
