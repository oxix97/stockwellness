package org.stockwellness.application.port.out.outbox;

import java.util.List;

import org.stockwellness.domain.outbox.OutboxEvent;

public interface OutboxPort {
    void save(OutboxEvent event);

    default boolean saveIfAbsent(OutboxEvent event, String lockKey) {
        save(event);
        return true;
    }

    List<OutboxEvent> findPendingEvents();
    void update(OutboxEvent event);
}
