package com.transactionaggregation.ingestion.file;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import com.transactionaggregation.ingestion.file.storage.BadRecord;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A record of a file that couldn't be stored, saved with its batch's checkpoint (the
 * {@code file_bad_records} table). The file's bad-transactions file is written from them.
 */
@Entity
@Table(name = "file_bad_records")
@IdClass(FailedRecord.Key.class)
class FailedRecord {

	@Id
	private String fileId;

	@Id
	private long recordNumber;

	/** {@code UNREADABLE}, {@code INVALID}, {@code CONFLICT} or {@code REJECTED}. */
	private String reason;

	@JdbcTypeCode(SqlTypes.JSON)
	private List<String> errors;

	/** The record as read. */
	private String payload;

	protected FailedRecord() {
	}

	FailedRecord(final String fileId, final BadRecord record) {
		this.fileId = fileId;
		this.recordNumber = record.recordNumber();
		this.reason = record.reason();
		this.errors = new ArrayList<>(record.errors());
		this.payload = record.payload();
	}

	long recordNumber() {
		return this.recordNumber;
	}

	BadRecord toBadRecord() {
		return new BadRecord(this.recordNumber, this.reason, this.errors, this.payload);
	}

	/**
	 * The primary key: a file and a record number in it.
	 *
	 * @param fileId the file
	 * @param recordNumber the record's position in it
	 */
	record Key(String fileId, long recordNumber) implements Serializable {

	}

}
