package dev.daksh.safesettle.api;

import dev.daksh.safesettle.service.BalanceService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;


@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final BalanceService balances;

    public AccountController(BalanceService balances) {
        this.balances = balances;
    }

    /**
     * Reads Postgres directly until the Redis cache lands in weekend three. source says so
     * in the response, so a caller is never guessing where the number came from.
     */
    @GetMapping("/{accountId}/balance")
    public BalanceResponse balance(@PathVariable Long accountId) {
        return balances.balance(accountId);
    }
}
