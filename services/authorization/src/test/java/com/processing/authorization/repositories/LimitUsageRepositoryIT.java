package com.processing.authorization.repositories;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final LocalDate DATE = LocalDate.of(2026, 11, 30);

    @Autowired private LimitUsageRepository usage;

    @Autowired private TransactionTemplate tx;

    @Autowired private JdbcTemplate jdbc;

    private final String pan = "400000" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);

    @BeforeEach
    void clearUsage() {
        jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
    }

    @Test
    void accumulatesUpToDailyLimitAndRejectsNextUnit() {
        assertThat(upsert(70)).isOne();
        assertAmounts(70);
        assertThat(upsert(30)).isOne();
        assertAmounts(100);
        assertThat(upsert(1)).isZero();
        assertAmounts(100);
    }

    private int upsert(int amount) {
        return tx.execute(s -> usage.upsertLimitUsage(pan, DATE, BigDecimal.valueOf(amount),
                BigDecimal.valueOf(100), BigDecimal.valueOf(1000)));
    }

    private void assertAmounts(int expected) {
        assertThat(usage.findAll()).singleElement().satisfies(row -> {
            assertThat(row.getPan()).isEqualTo(pan);
            assertThat(row.getUsageDate()).isEqualTo(DATE);
            assertThat(row.getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(expected));
            assertThat(row.getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(expected));
        });
    }
}
