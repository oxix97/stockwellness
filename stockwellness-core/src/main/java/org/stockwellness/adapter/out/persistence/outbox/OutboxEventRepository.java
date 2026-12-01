package org.stockwellness.adapter.out.persistence.outbox;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.domain.outbox.OutboxStatus;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {
    List<OutboxEvent> findAllByStatus(OutboxStatus status);

    boolean existsByTopicAndPayloadAndStatusIn(
            String topic,
            String payload,
            Collection<OutboxStatus> statuses
    );

    @Query(
            value = "SELECT * FROM outbox_event WHERE status = 'PENDING' ORDER BY id FOR UPDATE SKIP LOCKED",
            nativeQuery = true
    )
    List<OutboxEvent> findPendingEventsForUpdate();
}
