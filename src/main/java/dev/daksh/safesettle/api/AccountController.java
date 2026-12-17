package dev.daksh.safesettle.api;

import dev.daksh.safesettle.domain.Account;
import dev.daksh.safesettle.repo.AccountRepository;
import dev.daksh.safesettle.service.AccountNotFoundException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountRepository accounts;

    public AccountController(AccountRepository accounts) {
        this.accounts = accounts;
    }

    /**
     * Reads Postgres directly until the Redis cache lands in weekend three. source says so
     * in the response, so a caller is never guessing where the number came from.
     */
    @GetMapping("/{accountId}/balance")
    public BalanceResponse balance(@PathVariable Long accountId) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new AccountNotFoundException(accountId));
        return new BalanceResponse(account.getId(), account.getBalanceMinor(),
                account.getCurrency().trim(), Instant.now(), "DB", 0);
    }
}
