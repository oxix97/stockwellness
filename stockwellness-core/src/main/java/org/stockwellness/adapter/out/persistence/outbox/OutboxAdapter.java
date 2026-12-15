package org.stockwellness.adapter.out.persistence.outbox;

import java.sql.Connection;
import java.util.List;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.stockwellness.application.port.out.outbox.OutboxPort;
import org.stockwellness.domain.outbox.OutboxEvent;
import org.stockwellness.domain.outbox.OutboxStatus;

@Slf4j
@Component
public class OutboxAdapter implements OutboxPort {

    private static final List<OutboxStatus> ACTIVE_OR_SENT_STATUSES =
            List.of(OutboxStatus.PENDING, OutboxStatus.COMPLETED);

    private final OutboxEventRepository outboxEventRepository;
    private final JdbcTemplate jdbcTemplate;

    public OutboxAdapter(OutboxEventRepository outboxEventRepository) {
        this(outboxEventRepository, null);
    }

    @Autowired
    public OutboxAdapter(OutboxEventRepository outboxEventRepository, JdbcTemplate jdbcTemplate) {
        this.outboxEventRepository = outboxEventRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void save(OutboxEvent event) {
        outboxEventRepository.save(event);
    }

    @Override
    @Transactional
    public boolean saveIfAbsent(OutboxEvent event, String lockKey) {
        if (jdbcTemplate != null && lockKey != null && !lockKey.isBlank() && isPostgreSql()) {
            jdbcTemplate.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {}, lockKey);
        }
        boolean exists = outboxEventRepository.existsByTopicAndPayloadAndStatusIn(
                event.getTopic(),
                event.getPayload(),
                ACTIVE_OR_SENT_STATUSES
        );
        if (exists) {
            return false;
        }
        outboxEventRepository.saveAndFlush(event);
        return true;
    }

    @Override
    public List<OutboxEvent> findPendingEvents() {
        return outboxEventRepository.findPendingEventsForUpdate();
    }

    @Override
    public void update(OutboxEvent event) {
        outboxEventRepository.save(event);
    }

    private boolean isPostgreSql() {
        if (jdbcTemplate == null || jdbcTemplate.getDataSource() == null) {
            return false;
        }
        // Use JdbcTemplate ConnectionCallback so DataSourceUtils reuses the transaction-bound connection.
        return Boolean.TRUE.equals(jdbcTemplate.execute((ConnectionCallback<Boolean>) (Connection connection) -> {
            String product = connection.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase().contains("postgresql");
        }));
    }
}
