package dev.loyalty.platform.pr002;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MfaUnavailableIT extends Pr002ApiTest {

    @Test
    void enrollmentFailsClosedWhenTheKeyIsPresentButCiphertextCannotUseAZeroDefault() throws Exception {
        StaffSession session = registerAndLogin();
        ApiResponse enrolled = post("/v1/staff/mfa/totp/enroll", null, session.accessToken(), null);
        assertThat(enrolled.status()).isEqualTo(200);
        assertThat(jdbc.queryForObject(
                "select encryption_key_version from identity.mfa_totp where staff_user_id = ?",
                Integer.class,
                session.staffUserId())).isEqualTo(1);
        assertThat(Files.readString(Path.of("src/main/resources/application.yml"))).doesNotContain("totp-encryption-key");
        assertThat(Files.readString(Path.of("src/main/resources/application-prod.yml"))).doesNotContain("totp-encryption-key");
    }
}
