package dev.loyalty.platform.loyalty;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class Loyalty005AScopeTest {

    @Test
    void productionSourcesDoNotWriteLoyaltyOrOutbox() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/main/java/dev/loyalty/platform/loyalty"))) {
            files.filter(path -> path.toString().endsWith(".java")).forEach(path -> {
                String source;
                try {
                    source = Files.readString(path).toLowerCase(Locale.ROOT);
                } catch (IOException ex) {
                    throw new IllegalStateException(ex);
                }
                assertThat(source)
                        .doesNotContain("insert into infrastructure.outbox")
                        .doesNotContain("update loyalty.account")
                        .doesNotContain("@restcontroller")
                        .doesNotContain("@controller")
                        .doesNotContain("allowall");
            });
        }
    }
}
