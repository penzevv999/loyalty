package dev.loyalty.platform.loyalty.eligibility;

import java.util.UUID;

import dev.loyalty.platform.loyalty.api.LoyaltyErrorCode;
import dev.loyalty.platform.loyalty.api.LoyaltyFailure;
import dev.loyalty.platform.loyalty.tx.CallerTransaction;
import org.springframework.jdbc.core.simple.JdbcClient;

public final class JdbcLoyaltyEligibilityReader implements LoyaltyEligibilityReader {

    private final JdbcClient jdbc;

    public JdbcLoyaltyEligibilityReader(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void assertEligible(UUID organizationId, UUID locationId, UUID membershipId, UUID staffUserId) {
        CallerTransaction.requireWrite();
        if (organizationId == null || locationId == null || membershipId == null || staffUserId == null) {
            throw new LoyaltyFailure(LoyaltyErrorCode.INVALID_COMMAND);
        }
        lockApprovedOrganization(organizationId);
        lockActiveLocation(organizationId, locationId);
        UUID customerId = lockActiveMembership(organizationId, membershipId);
        lockActiveCustomer(customerId);
        lockActiveStaff(staffUserId);
        lockActiveBaristaRole(organizationId, staffUserId);
        lockActiveAssignment(organizationId, locationId, staffUserId);
    }

    private void lockApprovedOrganization(UUID organizationId) {
        if (jdbc.sql("""
                select id
                from organizations.organization
                where id = :id
                  and approval_status = 'APPROVED'
                for share
                """)
                .param("id", organizationId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.ORGANIZATION_NOT_APPROVED);
        }
    }

    private void lockActiveLocation(UUID organizationId, UUID locationId) {
        if (jdbc.sql("""
                select id
                from organizations.location
                where organization_id = :organizationId
                  and id = :locationId
                  and lifecycle_status = 'ACTIVE'
                for share
                """)
                .param("organizationId", organizationId)
                .param("locationId", locationId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.LOCATION_NOT_ACTIVE);
        }
    }

    private UUID lockActiveMembership(UUID organizationId, UUID membershipId) {
        return jdbc.sql("""
                select customer_id
                from customers.membership
                where organization_id = :organizationId
                  and id = :membershipId
                  and state = 'ACTIVE'
                for share
                """)
                .param("organizationId", organizationId)
                .param("membershipId", membershipId)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new LoyaltyFailure(LoyaltyErrorCode.MEMBERSHIP_NOT_ACTIVE));
    }

    private void lockActiveCustomer(UUID customerId) {
        if (jdbc.sql("""
                select id
                from customers.customer
                where id = :id
                  and status = 'ACTIVE'
                for share
                """)
                .param("id", customerId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.CUSTOMER_NOT_ACTIVE);
        }
    }

    private void lockActiveStaff(UUID staffUserId) {
        if (jdbc.sql("""
                select id
                from identity.staff_user
                where id = :id
                  and status = 'ACTIVE'
                for share
                """)
                .param("id", staffUserId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.STAFF_NOT_ACTIVE);
        }
    }

    private void lockActiveBaristaRole(UUID organizationId, UUID staffUserId) {
        if (jdbc.sql("""
                select staff_user_id
                from organizations.staff_role
                where organization_id = :organizationId
                  and staff_user_id = :staffUserId
                  and role = 'BARISTA'
                  and status = 'ACTIVE'
                for share
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.BARISTA_ROLE_REQUIRED);
        }
    }

    private void lockActiveAssignment(UUID organizationId, UUID locationId, UUID staffUserId) {
        if (jdbc.sql("""
                select staff_user_id
                from organizations.location_assignment
                where organization_id = :organizationId
                  and staff_user_id = :staffUserId
                  and location_id = :locationId
                  and status = 'ACTIVE'
                for share
                """)
                .param("organizationId", organizationId)
                .param("staffUserId", staffUserId)
                .param("locationId", locationId)
                .query(UUID.class)
                .optional()
                .isEmpty()) {
            throw new LoyaltyFailure(LoyaltyErrorCode.LOCATION_ASSIGNMENT_REQUIRED);
        }
    }
}
