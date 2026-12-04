package com.transactionaggregation.ingestion.file;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.UUID;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Leader election for file processing: only the leader processes files. Leadership is a
 * lease in the database ({@code file_processing_leader}). Every instance runs the same
 * heartbeat: the leader renews its lease, any other instance takes the lease once it has
 * expired (its holder stopped renewing: crashed, stalled, or lost the database). Expiry
 * is judged by the database's clock, so clock differences between instances don't matter.
 * Which instance consumes the file events topic is unrelated: any instance records file
 * events.
 * <p>
 * Locally, leadership counts only until the lease would expire, measured from just before
 * the last successful renewal, so an instance whose renewals stall stops processing by
 * itself. In addition, every write of file progress or of a final state checks the lease
 * in its own transaction (see {@link #holdsLeadership()}), so an instance that lost
 * leadership without noticing has its writes refused; the new leader resumes the file
 * from its last checkpoint. On shutdown the leader releases its lease, so another
 * instance takes over without waiting for it to expire.
 */
@Component
class FileLeadership implements ApplicationListener<ContextClosedEvent> {

	private static final Logger logger = LoggerFactory.getLogger(FileLeadership.class);

	private final FileProcessingLeaderRepository leases;

	private final String instanceId;

	private final Duration leaseDuration;

	/** {@link System#nanoTime()} until which this instance counts as the leader. */
	private volatile long leaderUntil;

	private volatile boolean leader;

	FileLeadership(final FileProcessingLeaderRepository leases, final FileProperties properties,
			final MeterRegistry registry) {
		this.leases = leases;
		this.instanceId = instanceId(properties.instanceId());
		this.leaseDuration = properties.leadership().leaseDuration();
		Gauge.builder("file.processing.leader", this, (leadership) -> leadership.isLeader() ? 1 : 0)
			.description("1 if this instance is the file processing leader")
			.register(registry);
	}

	/** Renews this instance's lease, or takes the lease if it has expired. */
	@Scheduled(fixedDelayString = "${transaction-aggregator.files.leadership.renew-interval}")
	void heartbeat() {
		long attemptedAt = System.nanoTime();
		boolean holds;
		try {
			holds = this.leases.acquireOrRenew(this.instanceId, this.leaseDuration.toMillis() / 1000.0) == 1;
		}
		catch (RuntimeException ex) {
			// Can't renew: leadership lapses locally when the lease would expire.
			logger.warn("Couldn't renew the file processing lease: {}", ex.getMessage());
			return;
		}
		if (holds) {
			this.leaderUntil = attemptedAt + this.leaseDuration.toNanos();
		}
		changeTo(holds);
	}

	/** Whether this instance is the leader: its lease is current, as last renewed. */
	boolean isLeader() {
		if (this.leader && System.nanoTime() - this.leaderUntil >= 0) {
			changeTo(false);
		}
		return this.leader;
	}

	/**
	 * Whether this instance's lease is current, checked in the caller's transaction and
	 * share-locking the lease until it ends, so leadership can't change hands until the
	 * caller's write has committed.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	boolean holdsLeadership() {
		boolean holds = !this.leases.findCurrentLease(this.instanceId).isEmpty();
		if (!holds) {
			changeTo(false);
		}
		return holds;
	}

	String instanceId() {
		return this.instanceId;
	}

	/**
	 * On shutdown, hands leadership over at once instead of letting the lease run out.
	 */
	@Override
	public void onApplicationEvent(final ContextClosedEvent event) {
		try {
			if (this.leases.release(this.instanceId) == 1) {
				logger.info("Released file processing leadership ({})", this.instanceId);
			}
		}
		catch (RuntimeException ex) {
			logger.warn("Couldn't release file processing leadership; it lapses when the lease expires: {}",
					ex.getMessage());
		}
		changeTo(false);
	}

	private synchronized void changeTo(final boolean holds) {
		if (holds && !this.leader) {
			logger.info("This instance ({}) is now the file processing leader", this.instanceId);
		}
		else if (!holds && this.leader) {
			logger.info("This instance ({}) is no longer the file processing leader", this.instanceId);
		}
		this.leader = holds;
	}

	private static String instanceId(final String configured) {
		if (configured != null && !configured.isBlank()) {
			return configured;
		}
		String host;
		try {
			host = InetAddress.getLocalHost().getHostName();
		}
		catch (UnknownHostException ex) {
			host = "unknown-host";
		}
		// Unique even when two instances share a host name.
		return host + "-" + UUID.randomUUID().toString().substring(0, 8);
	}

}
