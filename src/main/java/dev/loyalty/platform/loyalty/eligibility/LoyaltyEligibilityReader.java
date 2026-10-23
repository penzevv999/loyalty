package dev.loyalty.platform.loyalty.eligibility;

import java.util.UUID;

/**
 * Read-only V2 status gate. It must run on the JDBC connection of the caller transaction.
 * The staff id argument is the row to lock and read. It does not prove authentication.
 * Lock order is fixed: organization, location, membership, customer, staff user, BARISTA role, assignment.
 */
public interface LoyaltyEligibilityReader {

    void assertEligible(UUID organizationId, UUID locationId, UUID membershipId, UUID staffUserId);
}
