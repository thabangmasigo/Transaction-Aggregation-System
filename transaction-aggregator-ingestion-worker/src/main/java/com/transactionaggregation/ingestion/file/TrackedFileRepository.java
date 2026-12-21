package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.util.Optional;

import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;

/**
 * Files, used through {@link FileTracking}, which keeps the transactions and state rules.
 */
interface TrackedFileRepository extends JpaRepository<TrackedFile, String> {

	Optional<TrackedFile> findByState(FileState state);

	boolean existsByState(FileState state);

	long countByState(FileState state);

	/**
	 * The oldest file in a state, locked; a file locked by another transaction is skipped
	 * ({@code SKIP LOCKED}) rather than waited for.
	 * @param state the state
	 * @return the file, if any
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
	Optional<TrackedFile> findFirstByStateOrderByReceivedAtAscFileIdAsc(FileState state);

	@Query("select min(f.receivedAt) from TrackedFile f where f.state = :state")
	Optional<Instant> oldestReceivedAt(FileState state);

	Page<TrackedFile> findBySubmittedBy(String submittedBy, Pageable pageable);

}
