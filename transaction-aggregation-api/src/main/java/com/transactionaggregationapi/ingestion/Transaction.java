package com.transactionaggregationapi.ingestion;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * A transaction in the canonical format, as sent by the ingestion worker after transforming source records.
 * Amounts are always positive; {@link #direction()} says whether money left or entered the account.
 */
public record Transaction(
		@NotNull UUID transactionId,
		@NotBlank @Size(max = 50) String sourceSystem,
		@NotBlank @Size(max = 100) String sourceReference,
		@NotBlank @Size(max = 50) String customerId,
		@NotBlank @Size(max = 34) String accountNumber,
		@NotNull AccountType accountType,
		@NotNull TransactionType transactionType,
		@NotNull Direction direction,
		@NotNull @Positive @Digits(integer = 15, fraction = 4) BigDecimal amount,
		@NotNull @Pattern(regexp = "[A-Z]{3}", message = "must be a 3-letter ISO 4217 code") String currency,
		@NotNull OffsetDateTime transactionTimestamp,
		@NotNull Channel channel,
		@Size(max = 100) String merchantName,
		@Pattern(regexp = "\\d{4}", message = "must be a 4-digit merchant category code") String merchantCategoryCode,
		@Size(max = 100) String merchantCity,
		@Size(max = 255) String description,
		UUID relatedTransactionId) {

	public enum AccountType { CHEQUE, SAVINGS, CREDIT_CARD }

	public enum Direction { DEBIT, CREDIT }

	public enum TransactionType {
		CARD_PURCHASE, ATM_WITHDRAWAL, EFT_PAYMENT, DEBIT_ORDER, PREPAID_PURCHASE, EFT_RECEIVED,
		CASH_DEPOSIT, INTERNAL_TRANSFER, FEE, SALARY, REVERSAL
	}

	public enum Channel {
		POS, ONLINE, ATM, EFT, MOBILE_APP, INTERNET_BANKING, USSD, BRANCH, DEBIT_ORDER, SYSTEM
	}

}
