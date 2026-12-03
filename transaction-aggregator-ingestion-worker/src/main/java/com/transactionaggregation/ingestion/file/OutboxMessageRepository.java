package com.transactionaggregation.ingestion.file;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

/** File outcome events waiting to be sent, see {@link Outbox}. */
interface OutboxMessageRepository extends JpaRepository<OutboxMessage, Long> {

	List<OutboxMessage> findTop100ByPublishedAtIsNullOrderById();

}
