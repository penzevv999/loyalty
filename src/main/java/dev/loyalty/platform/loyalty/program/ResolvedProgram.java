package dev.loyalty.platform.loyalty.program;

import java.util.UUID;

import dev.loyalty.platform.loyalty.rules.ProgramRules;

public record ResolvedProgram(UUID id, int versionNumber, String programType, ProgramRules rules) {
}
