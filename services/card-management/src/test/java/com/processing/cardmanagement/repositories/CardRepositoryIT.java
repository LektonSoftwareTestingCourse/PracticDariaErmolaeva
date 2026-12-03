package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({CardRepositoryPersistenceAdapter.class, CardPersistenceMapperImpl.class, CardExpiryDateMapper.class})
class CardRepositoryIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired private CardRepository cards;

    @Autowired private TransactionTemplate tx;

    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void clearCards() {
        jdbc.execute("TRUNCATE cards RESTART IDENTITY CASCADE");
    }

    @Test
    void readsAllFieldsAfterCommit() {
        Card card = card();
        tx.executeWithoutResult(s -> cards.create(card));
        var found = tx.execute(s -> cards.findByPan(card.pan()));
        assertThat(found).contains(card);
    }

    @Test
    void rejectsAnotherActiveCardWithSamePan() {
        Card first = card();
        tx.executeWithoutResult(s -> cards.create(first));
        Card duplicate = first.copyWithPan(first.pan());
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> cards.create(duplicate)))
                .isInstanceOf(PanCollisionException.class);
    }

    @Test
    void reusesPanOfSoftDeletedCard() {
        Card first = card();
        tx.executeWithoutResult(s -> {
            cards.create(first);
            jdbc.update("UPDATE cards SET status = 'DELETED' WHERE id = ?", first.id());
        });
        Card replacement = first.copyWithPan(first.pan());
        tx.executeWithoutResult(s -> cards.create(replacement));
        var found = tx.execute(s -> cards.findByPan(first.pan()));
        assertThat(found).get().extracting(Card::id).isEqualTo(replacement.id());
    }

    private Card card() {
        String pan = "400000" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);
        return new Card(UUID.randomUUID(), pan, "400000", "TEST CARD", YearMonth.of(2031, 7),
                CardStatus.ACTIVE, "643", BigDecimal.valueOf(500), BigDecimal.valueOf(3000),
                BigDecimal.valueOf(1200), "ISS001", Instant.parse("2026-01-10T12:34:56Z"));
    }
}
