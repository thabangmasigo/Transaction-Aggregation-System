package com.transactionaggregation.ingestion.file;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import com.transactionaggregation.ingestion.WorkerProperties;
import com.transactionaggregation.ingestion.api.AggregationApiClient;
import com.transactionaggregation.ingestion.api.BatchIngestion;
import com.transactionaggregation.ingestion.api.BatchRejectedException;
import com.transactionaggregation.ingestion.api.CanonicalTransaction;
import com.transactionaggregation.ingestion.file.storage.BadRecord;
import com.transactionaggregation.ingestion.file.storage.FileFormat;
import com.transactionaggregation.ingestion.file.storage.FileStore;
import com.transactionaggregation.ingestion.file.storage.RecordReader;
import com.transactionaggregation.ingestion.file.storage.S3Location;
import com.transactionaggregation.ingestion.source.SourceTransactionMapper;

import org.springframework.stereotype.Component;

/**
 * Streams a file's records to the API, resuming after its checkpoint. Records are
 * transformed like transaction events (see {@link SourceTransactionMapper}) and sent in
 * batches of the API's batch size. Each batch's outcome is saved in one transaction: the
 * records that couldn't be stored, and the checkpoint after the batch. After a crash or
 * restart the file resumes after the last saved batch; a batch sent again is harmless,
 * since the API stores idempotently and a record's first failure is kept.
 * <p>
 * It stops after a batch if the file was cancelled, and before the next record if the
 * worker is shutting down. If the API or S3 is unavailable it throws, and the file is
 * tried again from its checkpoint later.
 */
@Component
class FileIngestion {

	enum Outcome {

		/** The whole file has been sent; its bad records are saved. */
		READ,
		/** Stopped because the file was cancelled. */
		CANCELLED,
		/**
		 * Stopped because the worker is shutting down or isn't the file processing leader
		 * any more; the file resumes from its last checkpoint, on the leader.
		 */
		STOPPED

	}

	private final FileStore fileStore;

	private final SourceTransactionMapper mapper;

	private final AggregationApiClient api;

	private final FileTracking files;

	private final FileMetrics metrics;

	private final int batchSize;

	FileIngestion(final FileStore fileStore, final SourceTransactionMapper mapper, final AggregationApiClient api,
			final FileTracking files, final FileMetrics metrics, final WorkerProperties properties) {
		this.fileStore = fileStore;
		this.mapper = mapper;
		this.api = api;
		this.files = files;
		this.metrics = metrics;
		this.batchSize = properties.aggregationApi().batchSize();
	}

	Outcome ingest(final TrackedFile file, final BooleanSupplier stopping) {
		if (file.recordsRead() != null) {
			// Read completely before a restart; only the bad-transactions file is left.
			return Outcome.READ;
		}
		Progress progress = new Progress(file);
		List<String> columns;
		try (InputStream input = this.fileStore.open(S3Location.parse(file.location()))) {
			columns = RecordReader.read(input, FileFormat.valueOf(file.format()), (record) -> {
				progress.recordsRead++;
				if (record.number() <= file.checkpointRecord()) {
					return; // sent before a restart
				}
				if (stopping.getAsBoolean()) {
					// The batch so far isn't saved; it's read again on resume.
					throw new Stop(Outcome.STOPPED);
				}
				progress.add(record, this.mapper);
				if (progress.pending() >= this.batchSize) {
					stopIfNeeded(send(file, progress));
				}
			});
		}
		catch (Stop stop) {
			return stop.outcome;
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
		if (progress.hasUnsaved()) {
			try {
				stopIfNeeded(send(file, progress));
			}
			catch (Stop stop) {
				return stop.outcome;
			}
		}
		List<String> warnings = new ArrayList<>();
		if (file.expectedRecordCount() != null && file.expectedRecordCount() != progress.recordsRead) {
			warnings.add("expected " + file.expectedRecordCount() + " records, read " + progress.recordsRead);
		}
		this.files.read(file.fileId(), progress.recordsRead, columns, warnings, Instant.now());
		return Outcome.READ;
	}

	/**
	 * Sends the batch to the API and saves its outcome with the checkpoint after it.
	 * @return whether to go on, or stop because the file was cancelled or this instance
	 * isn't the leader any more (then its outcome isn't saved; the leader sends the batch
	 * again)
	 */
	private FileTracking.CheckpointResult send(final TrackedFile file, final Progress progress) {
		List<Progress.Item> batch = progress.batch;
		List<BadRecord> bad = new ArrayList<>(progress.unreadable);
		long created = 0;
		long duplicate = 0;
		if (!batch.isEmpty()) {
			List<CanonicalTransaction> transactions = batch.stream().map(Progress.Item::transaction).toList();
			try {
				for (BatchIngestion.Result result : this.api.ingest(transactions)) {
					Progress.Item item = batch.get(result.index());
					if (result.status() == BatchIngestion.Status.SUCCESS) {
						if ("DUPLICATE".equals(result.outcome())) {
							duplicate++;
						}
						else {
							created++;
						}
					}
					else {
						bad.add(new BadRecord(item.number(), result.outcome(), result.errors(), item.payload()));
					}
				}
			}
			catch (BatchRejectedException ex) {
				// Sending the same batch again would be rejected again.
				batch.forEach((item) -> bad
					.add(new BadRecord(item.number(), "REJECTED", List.of(ex.getMessage()), item.payload())));
			}
		}
		progress.created += created;
		progress.duplicate += duplicate;
		FileTracking.CheckpointResult result = this.files.checkpoint(file.fileId(),
				new FileTracking.Checkpoint(progress.last, progress.created, progress.duplicate), bad, Instant.now());
		if (result != FileTracking.CheckpointResult.NOT_LEADER) {
			this.metrics.records(created, duplicate, bad.size());
		}
		progress.saved();
		return result;
	}

	private static void stopIfNeeded(final FileTracking.CheckpointResult result) {
		switch (result) {
			case CONTINUE -> {
			}
			case CANCEL_REQUESTED -> throw new Stop(Outcome.CANCELLED);
			case NOT_LEADER -> throw new Stop(Outcome.STOPPED);
		}
	}

	/**
	 * One pass over a file: its totals from the last checkpoint on, and the records not
	 * yet saved.
	 */
	private static final class Progress {

		private final List<Item> batch = new ArrayList<>();

		private final List<BadRecord> unreadable = new ArrayList<>();

		private long last;

		private long created;

		private long duplicate;

		private long recordsRead;

		Progress(final TrackedFile file) {
			this.last = file.checkpointRecord();
			this.created = file.recordsCreated();
			this.duplicate = file.recordsDuplicate();
		}

		void add(final RecordReader.Record record, final SourceTransactionMapper mapper) {
			this.last = record.number();
			switch (record) {
				case RecordReader.Parsed parsed -> {
					switch (mapper.map(parsed.value())) {
						case SourceTransactionMapper.Mapped mapped ->
							this.batch.add(new Item(record.number(), mapped.transaction(), parsed.value()));
						case SourceTransactionMapper.Unreadable notMapped -> this.unreadable
							.add(new BadRecord(record.number(), "UNREADABLE", notMapped.errors(), parsed.value()));
					}
				}
				case RecordReader.Unparsed unparsed -> this.unreadable
					.add(new BadRecord(record.number(), "UNREADABLE", unparsed.errors(), unparsed.payload()));
			}
		}

		/** Records read but not yet saved, whether or not they go to the API. */
		int pending() {
			return this.batch.size() + this.unreadable.size();
		}

		boolean hasUnsaved() {
			return pending() > 0;
		}

		void saved() {
			this.batch.clear();
			this.unreadable.clear();
		}

		record Item(long number, CanonicalTransaction transaction, String payload) {

		}

	}

	private static final class Stop extends RuntimeException {

		private final Outcome outcome;

		Stop(final Outcome outcome) {
			super(null, null, false, false);
			this.outcome = outcome;
		}

	}

}
