package com.gouravks.jobqueue.support;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** Sets up and inspects queue state directly in the database, independent of the code under test. */
@TestComponent
public class QueueDatabase {

    private final JdbcTemplate jdbc;
    private final RedisConnectionFactory redis;

    public QueueDatabase(JdbcTemplate jdbc, RedisConnectionFactory redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    public void clear() {
        jdbc.execute("TRUNCATE jobs");
        try (RedisConnection connection = redis.getConnection()) {
            connection.serverCommands().flushDb();
        }
    }

    public UUID insertPending(String tenant) {
        return insert(tenant, "PENDING", null, Duration.ZERO);
    }

    public UUID insertPending(String tenant, Duration age) {
        return insert(tenant, "PENDING", null, age);
    }

    public UUID insertWithStatus(String tenant, String status) {
        return insert(tenant, status, null, Duration.ZERO);
    }

    /** A negative {@code leaseRemaining} means the lease has already expired. */
    public UUID insertRunning(String tenant, Duration leaseRemaining) {
        return insert(tenant, "RUNNING", leaseRemaining, Duration.ZERO);
    }

    public Map<String, Object> row(UUID id) {
        return jdbc.queryForMap("SELECT * FROM jobs WHERE id = ?", id);
    }

    public int count(String tenant, String status) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM jobs WHERE tenant_id = ? AND status = ?", Integer.class, tenant, status);
    }

    private UUID insert(String tenant, String status, Duration leaseRemaining, Duration age) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO jobs (id, tenant_id, payload, status, lease_until, created_at)
                VALUES (?, ?, '{"type": "test"}', ?,
                        now() + make_interval(secs => CAST(? AS double precision)),
                        now() - make_interval(secs => CAST(? AS double precision)))
                """,
                id, tenant, status,
                leaseRemaining == null ? null : (double) leaseRemaining.toSeconds(),
                (double) age.toSeconds());
        return id;
    }
}
