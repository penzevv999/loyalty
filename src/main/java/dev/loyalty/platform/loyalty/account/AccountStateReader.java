package dev.loyalty.platform.loyalty.account;

import dev.loyalty.platform.loyalty.api.AccountState;
import dev.loyalty.platform.loyalty.api.AccountStateQuery;

public interface AccountStateReader {

    AccountState getAccountState(AccountStateQuery query);
}
