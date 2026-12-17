package dev.daksh.safesettle.service;

public class AccountNotFoundException extends RuntimeException {
    public AccountNotFoundException(Long accountId) {
        super("No account " + accountId);
    }
}
