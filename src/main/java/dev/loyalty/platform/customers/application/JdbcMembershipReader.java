package dev.loyalty.platform.customers.application;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JdbcMembershipReader implements MembershipReader {

    private final JdbcClient jdbc;

    public JdbcMembershipReader(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<MembershipView> findByOrganizationAndId(UUID organizationId, UUID membershipId) {
        return jdbc.sql("""
                select organization_id, id, customer_id, state, frozen_at
                from customers.membership
                where organization_id = :organizationId and id = :membershipId
                """)
                .param("organizationId", organizationId)
                .param("membershipId", membershipId)
                .query((rs, row) -> new MembershipView(
                        rs.getObject("organization_id", UUID.class),
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getString("state"),
                        rs.getObject("frozen_at", OffsetDateTime.class) == null
                                ? null
                                : rs.getObject("frozen_at", OffsetDateTime.class).toInstant()))
                .optional();
    }
}
