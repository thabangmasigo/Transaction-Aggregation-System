package com.transactionaggregation.ingestion.file;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

/**
 * The leader lease, used through {@link FileLeadership}. Native SQL, so that expiry is
 * decided by the database's clock in a single atomic statement.
 */
interface FileProcessingLeaderRepository extends JpaRepository<FileProcessingLeader, Short> {

	/**
	 * Takes the lease when there's none or it has expired, or renews it when this
	 * instance holds it; otherwise changes nothing.
	 * @param holder this instance
	 * @param leaseSeconds how long the lease lasts from now
	 * @return 1 if this instance now holds the lease, 0 if another instance does
	 */
	@Modifying
	@Transactional
	@Query(value = """
			INSERT INTO file_processing_leader AS l (id, holder, acquired_at, renewed_at, expires_at)
			VALUES (1, :holder, now(), now(), now() + make_interval(secs => :leaseSeconds))
			ON CONFLICT (id) DO UPDATE
			SET holder = EXCLUDED.holder,
			    acquired_at = CASE WHEN l.holder = EXCLUDED.holder THEN l.acquired_at ELSE now() END,
			    renewed_at = now(),
			    expires_at = EXCLUDED.expires_at
			WHERE l.holder = EXCLUDED.holder OR l.expires_at < now()
			""", nativeQuery = true)
	int acquireOrRenew(String holder, double leaseSeconds);

	/**
	 * Ends this instance's lease now, so another instance can take over at once.
	 * @param holder this instance
	 * @return 1 if it held the lease
	 */
	@Modifying
	@Transactional
	@Query(value = "UPDATE file_processing_leader SET expires_at = now() WHERE id = 1 AND holder = :holder",
			nativeQuery = true)
	int release(String holder);

	/**
	 * This instance's lease if it's current, share-locked until the caller's transaction
	 * ends: the lease can't be taken over until a write made under it has committed.
	 * @param holder this instance
	 * @return the holder, if this instance's lease is current; empty otherwise
	 */
	@Query(value = """
			SELECT holder FROM file_processing_leader
			WHERE id = 1 AND holder = :holder AND expires_at > now()
			FOR SHARE
			""", nativeQuery = true)
	List<String> findCurrentLease(String holder);

}
