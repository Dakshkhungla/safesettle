package dev.daksh.safesettle.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/** Money is an integer number of minor units (paise). Never a decimal, never a double. */
public record TransferRequest(
        @NotNull Long fromAccountId,
        @NotNull Long toAccountId,
        @Positive long amountMinor,
        @NotBlank @Size(min = 3, max = 3) String currency) {
}
