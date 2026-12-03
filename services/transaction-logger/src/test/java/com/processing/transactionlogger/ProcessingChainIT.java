package com.processing.transactionlogger;

import com.fasterxml.jackson.databind.JsonNode;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.cardmanagement.CreateCardRequest;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.http.MediaType.APPLICATION_JSON;

@Testcontainers
class ProcessingChainIT {
    private static final Network NETWORK = Network.newNetwork();

    private static final String QUEUE = "transaction-log";

    private static final String DLQ = "transaction-log-dlq";

    private static final BigDecimal AMOUNT = BigDecimal.valueOf(125);

    private static final ConditionFactory DELIVERY = await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100));

    private static final String BROKER_PASSWORD = UUID.randomUUID().toString();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK).withNetworkAliases("db");

    @Container
    static final GenericContainer<?> BROKER = new GenericContainer<>("rabbitmq:3.13-management")
            .withNetwork(NETWORK).withNetworkAliases("broker").withExposedPorts(5672)
            .withEnv("RABBITMQ_DEFAULT_USER", "smp").withEnv("RABBITMQ_DEFAULT_PASS", BROKER_PASSWORD)
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

    @Container
    static final GenericContainer<?> STUBS = new GenericContainer<>("wiremock/wiremock:3.13.1")
            .withNetwork(NETWORK).withNetworkAliases("stubs").withExposedPorts(8080)
            .withCopyFileToContainer(MountableFile.forClasspathResource("wiremock/dependencies.json"),
                    "/home/wiremock/mappings/dependencies.json")
            .waitingFor(Wait.forHttp("/__admin/mappings"));

    @Container
    static final GenericContainer<?> CARDS = service("card-management");
    @Container
    static final GenericContainer<?> AUTH = service("authorization").dependsOn(CARDS, STUBS)
            .withEnv("CARD_MGMT_URL", "http://card-management:8080").withEnv("BIN_LOOKUP_URL", "http://stubs:8080");
    @Container
    static final GenericContainer<?> LOGGER = service("transaction-logger")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true");
    @Container
    static final GenericContainer<?> SWITCH = service("switch").dependsOn(AUTH, LOGGER)
            .withEnv("AUTH_URL", "http://authorization:8080").withEnv("MERCHANT_URL", "http://stubs:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080");

    private final RestClient http = RestClient.create();

    private JdbcTemplate db;

    private CachingConnectionFactory connection;

    private RabbitTemplate rabbit;

    private RabbitAdmin admin;

    private final String stan = Integer.toString(ThreadLocalRandom.current().nextInt(100000, 1000000));

    private static GenericContainer<?> service(String name) {
        Path jar = Path.of("..", name, "target", name + "-1.0.0.jar");
        return new GenericContainer<>("eclipse-temurin:21.0.12_8-jre")
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app.jar")
                .withCommand("java", "-Xmx192m", "-XX:ActiveProcessorCount=2", "-jar", "/app.jar")
                .withNetwork(NETWORK).withNetworkAliases(name).withExposedPorts(8080)
                .withEnv("SERVER_PORT", "8080").withEnv("PORT", "8080")
                .withEnv("POSTGRES_HOST", "db").withEnv("POSTGRES_DB", POSTGRES.getDatabaseName())
                .withEnv("POSTGRES_USER", POSTGRES.getUsername()).withEnv("POSTGRES_PASSWORD", POSTGRES.getPassword())
                .withEnv("SPRING_RABBITMQ_HOST", "broker").withEnv("SPRING_RABBITMQ_USERNAME", "smp")
                .withEnv("SPRING_RABBITMQ_PASSWORD", BROKER_PASSWORD).dependsOn(POSTGRES, BROKER)
                .waitingFor(Wait.forHttp("/actuator/health"));
    }

    @BeforeEach
    void clearState() {
        db = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        db.execute("TRUNCATE cards, reservations, outbox_event, limit_usage, transactions RESTART IDENTITY CASCADE");
        connection = new CachingConnectionFactory(BROKER.getHost(), BROKER.getMappedPort(5672));
        connection.setUsername("smp");
        connection.setPassword(BROKER_PASSWORD);
        rabbit = new RabbitTemplate(connection);
        admin = new RabbitAdmin(connection);
        admin.purgeQueue(QUEUE, false);
        admin.purgeQueue(DLQ, false);
        http.delete().uri(url(STUBS, "/__admin/requests")).retrieve().toBodilessEntity();
    }

    @AfterEach
    void closeConnection() {
        if (connection != null) {
            connection.destroy();
        }
    }

    @Test
    void approvedPurchaseCreatesReservationUpdatesLimitsAndReachesJournal() {
        String pan = createCard();
        var request = new AuthorizationRequest("0100", stan, pan, "000000", AMOUNT, "643", Instant.now(),
                "TERM0001", "POS", "MERCH0000000001", "5411", "ACQ001", "ISS001");
        var response = http.post().uri(url(SWITCH, "/api/internal/route")).contentType(APPLICATION_JSON)
                .body(request).retrieve().body(AuthorizationResponse.class);
        assertThat(response).isNotNull();
        assertThat(response.status()).as("STAN %s: %s", stan, response.declineReason()).isEqualTo("APPROVED");
        assertThat(response.stan()).isEqualTo(stan);
        assertThat(response.rrn()).matches("[0-9]{12}");

        assertThat(db.queryForObject("SELECT reservation_amount FROM reservations WHERE pan=? AND rrn=? AND status='RESERVED'",
                BigDecimal.class, pan, response.rrn())).isEqualByComparingTo(AMOUNT);
        assertThat(db.queryForObject("SELECT daily_amount FROM limit_usage WHERE pan=?", BigDecimal.class, pan))
                .isEqualByComparingTo(AMOUNT);
        DELIVERY.untilAsserted(() ->
                assertThat(db.queryForObject("""
                        SELECT count(*) FROM transactions WHERE rrn=? AND stan=? AND pan=?
                        AND status='APPROVED' AND amount=? AND acquiring_fee=7
                        """, Integer.class, response.rrn(), stan, pan, AMOUNT)).isOne());
        var calls = http.post().uri(url(STUBS, "/__admin/requests/count")).contentType(APPLICATION_JSON)
                .body(Map.of("method", "GET", "url", "/api/bin/400000")).retrieve().body(JsonNode.class);
        assertThat(calls.required("count").asInt()).isOne();
    }

    @Test
    void rejectsPoisonMessageAndStoresNextDelivery() {
        byte[] broken = ("{\"stan\":\"" + stan).getBytes(StandardCharsets.UTF_8);
        rabbit.send("smp.transactions", "transaction.log",
                MessageBuilder.withBody(broken).setContentType("application/json").build());
        Message dead = DELIVERY
                .until(() -> rabbit.receive(DLQ), Objects::nonNull);
        assertThat(dead.getBody()).isEqualTo(broken);
        assertThat(dead.getMessageProperties().getXDeathHeader()).singleElement().satisfies(death -> {
            assertThat(death.get("queue")).isEqualTo(QUEUE);
            assertThat(death.get("reason")).isEqualTo("rejected");
            assertThat(death.get("count")).isEqualTo(1L);
        });
        assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isZero();

        UUID id = UUID.randomUUID();
        String rrn = Long.toString(ThreadLocalRandom.current().nextLong(100_000_000_000L, 1_000_000_000_000L));
        Instant now = Instant.now();
        var valid = new TransactionRequest(id, "0100", stan, rrn, createCard(), "000000", AMOUNT, "643",
                "TERM0001", "POS", "MERCH0000000001", "5411", "ACQ001", "ISS001", BigDecimal.ZERO,
                TransactionStatus.APPROVED, null, "ABC123", 1, now, now);
        rabbit.convertAndSend("smp.transactions", "transaction.log", valid);
        DELIVERY.untilAsserted(() ->
                assertThat(db.queryForObject("SELECT count(*) FROM transactions WHERE id=? AND rrn=? AND stan=?",
                        Integer.class, id, rrn, stan)).isOne());
    }

    private String createCard() {
        var card = new CreateCardRequest("400000", "TEST CARD", "643", BigDecimal.valueOf(1000),
                BigDecimal.valueOf(5000), BigDecimal.valueOf(3000));
        return http.post().uri(url(CARDS, "/api/cards")).contentType(APPLICATION_JSON)
                .body(card).retrieve().body(JsonNode.class).required("pan").asText();
    }

    private static String url(GenericContainer<?> container, String path) {
        return "http://" + container.getHost() + ":" + container.getMappedPort(8080) + path;
    }
}
