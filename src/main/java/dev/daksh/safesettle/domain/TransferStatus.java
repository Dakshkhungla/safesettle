package dev.daksh.safesettle.domain;

/**
 * INITIATED -> DEBITED -> CREDITED -> SETTLED, all inside one Postgres transaction.
 * Any pre-SETTLED state -> FAILED. SETTLED -> REVERSED, as a second compensating transfer.
 *
 * The intermediate states are written but never observed: a reader in another session only
 * ever sees the terminal state. They exist so every transition is an UPDATE guarded by the
 * expected current state, and so an external rail, where the credit is not local, has a
 * state to sit in.
 */
public enum TransferStatus {
    INITIATED,
    DEBITED,
    CREDITED,
    SETTLED,
    FAILED,
    REVERSED;

    public boolean isTerminal() {
        return this == SETTLED || this == FAILED || this == REVERSED;
    }
}
