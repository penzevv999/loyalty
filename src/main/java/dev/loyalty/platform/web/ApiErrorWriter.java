package dev.loyalty.platform.web;

import java.io.IOException;
import java.util.UUID;

import dev.loyalty.platform.shared.DomainFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

@Component
public class ApiErrorWriter {

    public static final String TRACE_ID = "loyalty.traceId";

    public void write(HttpServletRequest request, HttpServletResponse response, DomainFailure failure) throws IOException {
        write(request, response, failure.httpStatus(), failure.code(), failure.getMessage());
    }

    public void write(HttpServletRequest request, HttpServletResponse response, int status, String code, String message)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        String traceId = currentTraceId(request);
        response.getWriter().write("{\"code\":\"" + code + "\",\"message\":\"" + message + "\",\"traceId\":\"" + traceId + "\"}");
    }

    public static String currentTraceId(HttpServletRequest request) {
        Object existing = request == null ? null : request.getAttribute(TRACE_ID);
        if (existing instanceof String traceId && !traceId.isBlank()) {
            return traceId;
        }
        return UUID.randomUUID().toString();
    }
}
