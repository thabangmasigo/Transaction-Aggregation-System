package com.transactionaggregation.ingestion.file;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/** Records of files that couldn't be stored, used through {@link FileTracking}. */
interface FailedRecordRepository extends JpaRepository<FailedRecord, FailedRecord.Key> {

	List<FailedRecord> findByFileIdOrderByRecordNumber(String fileId);

	@Query("select r.recordNumber from FailedRecord r where r.fileId = :fileId and r.recordNumber in :numbers")
	List<Long> findRecordNumbers(String fileId, Collection<Long> numbers);

	@Modifying
	@Query("delete from FailedRecord r where r.fileId = :fileId")
	int deleteByFileId(String fileId);

	/**
	 * Files finished before the cutoff that still have failed records. A file in progress
	 * has no {@code finishedAt}, so it's never included.
	 * @param cutoff the latest finish time included
	 * @return the files' ids
	 */
	@Query("""
			select f.fileId from TrackedFile f
			where f.finishedAt < :cutoff and exists (select r from FailedRecord r where r.fileId = f.fileId)
			""")
	List<String> findFilesFinishedBefore(Instant cutoff);

}
