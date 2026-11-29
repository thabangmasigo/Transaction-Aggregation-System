CREATE TABLE transactions (
    transaction_id         UUID          PRIMARY KEY,
    source_system          VARCHAR(50)   NOT NULL,
    source_reference       VARCHAR(100)  NOT NULL,
    customer_id            VARCHAR(50)   NOT NULL,
    account_number         VARCHAR(34)   NOT NULL,
    account_type           VARCHAR(20)   NOT NULL,
    transaction_type       VARCHAR(30)   NOT NULL,
    direction              VARCHAR(6)    NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount                 NUMERIC(19,4) NOT NULL CHECK (amount > 0),
    currency               CHAR(3)       NOT NULL,
    transaction_timestamp  TIMESTAMPTZ   NOT NULL,
    channel                VARCHAR(30)   NOT NULL,
    merchant_name          VARCHAR(100),
    merchant_category_code CHAR(4),
    merchant_city          VARCHAR(100),
    description            VARCHAR(255),
    related_transaction_id UUID,
    -- SHA-256 of the normalized content, used to tell an idempotent resend from a conflicting one.
    fingerprint            CHAR(64)      NOT NULL,
    received_at            TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_transactions_source_reference UNIQUE (source_system, source_reference)
);

CREATE INDEX ix_transactions_customer_timestamp ON transactions (customer_id, transaction_timestamp);
