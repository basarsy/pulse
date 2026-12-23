package com.pulse.connected.messaging;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.modulith.events.CompletedEventPublications;
import org.springframework.modulith.events.FailedEventPublications;
import org.springframework.modulith.events.ResubmissionOptions;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Keeps the transactional outbox (Spring Modulith's event_publication table) healthy:
 * resubmits publications whose listener failed (e.g. Kafka was unavailable) and purges
 * completed publications after a retention period.
 *
 * <p>Only failed publications are resubmitted. Others may still be waiting for a free thread, and
 * would be sent twice. Those left behind by a stopped pod are marked failed by Modulith's staleness
 * monitor ({@code spring.modulith.events.staleness}).
 */
@Component
class OutboxMaintenance {

    private static final Logger log = LoggerFactory.getLogger(OutboxMaintenance.class);

    private final FailedEventPublications failed;
    private final CompletedEventPublications completed;
    private final Duration retryAfter;
    private final Duration retention;

    OutboxMaintenance(FailedEventPublications failed,
                      CompletedEventPublications completed,
                      @Value("${pulse.outbox.retry-after:PT1M}") Duration retryAfter,
                      @Value("${pulse.outbox.retention:P7D}") Duration retention) {
        this.failed = failed;
        this.completed = completed;
        this.retryAfter = retryAfter;
        this.retention = retention;
    }

    @Scheduled(fixedDelayString = "${pulse.outbox.resubmit-interval-ms:60000}")
    @SchedulerLock(name = "outbox-resubmit",
            lockAtLeastFor = "#{${pulse.outbox.resubmit-interval-ms:60000}L * 8 / 10}",
            lockAtMostFor = "#{T(java.lang.Math).max(${pulse.outbox.resubmit-interval-ms:60000}L, 300000L)}")
    void resubmitFailedPublications() {
        failed.resubmit(ResubmissionOptions.defaults().withMinAge(retryAfter).withBatchSize(Integer.MAX_VALUE));
    }

    @Scheduled(fixedDelayString = "${pulse.outbox.purge-interval-ms:3600000}")
    @SchedulerLock(name = "outbox-purge",
            lockAtLeastFor = "#{${pulse.outbox.purge-interval-ms:3600000}L * 8 / 10}",
            lockAtMostFor = "#{T(java.lang.Math).max(${pulse.outbox.purge-interval-ms:3600000}L, 300000L)}")
    void purgeCompletedPublications() {
        completed.deletePublicationsOlderThan(retention);
        log.debug("Purged completed outbox publications older than {}", retention);
    }
}
