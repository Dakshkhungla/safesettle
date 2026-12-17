package dev.daksh.safesettle.service;

public class InsufficientFundsException extends RuntimeException {
    public InsufficientFundsException(Long accountId, long balanceMinor, long requestedMinor) {
        super("Account " + accountId + " has " + balanceMinor + ", transfer needs " + requestedMinor);
    }
}
