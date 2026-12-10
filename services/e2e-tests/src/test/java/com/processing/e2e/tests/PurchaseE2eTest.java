package com.processing.e2e.tests;

import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class PurchaseE2eTest {
    private static final String GATEWAY = "http://localhost:" + System.getenv().getOrDefault("GATEWAY_PORT", "8080");

    private static final String BIN_LOOKUP = "http://localhost:" + System.getenv().getOrDefault("BIN_LOOKUP_PORT", "8096");
    
    private static final int BALANCE = 10_000;
    
    private static final int PURCHASE = 1_500;

    @BeforeClass
    public void waitForGateway() {
        await().atMost(90, SECONDS).ignoreExceptions().until(() -> api().get("/health").statusCode() == 200);
    }

    @Test(description = "TC-001: Покупка APPROVED 00, списание ровно на сумму, запись в логгере")
    public void approvedPurchase() {
        String pan = createCard(50_000);
        String rrn = purchase(pan, PURCHASE, "00", null);
        assertBalance(pan, BALANCE - PURCHASE);
        awaitNotification(pan, rrn, "CardServiceReserveEvent");
    }

    @Test(description = "TC-002: Отказ 51 (недостаточно средств), баланс не изменился, резерв не создан")
    public void insufficientFunds() throws Exception {
        String pan = createCard(50_000);
        purchase(pan, BALANCE + 1, "51", "INSUFFICIENT_FUNDS");
        assertBalance(pan, BALANCE);
        assertEquals(count(pan, "SELECT count(*) FROM reservations WHERE pan = :'pan'"), 0);
    }

    @Test(description = "TC-003: Отказ 61 (превышен лимит), баланс и счётчики лимитов не изменились")
    public void dailyLimitExceeded() throws Exception {
        String pan = createCard(PURCHASE - 1);
        purchase(pan, PURCHASE, "61", "EXCEEDS_AMOUNT_LIMIT");
        assertBalance(pan, BALANCE);
        assertEquals(count(pan, "SELECT count(*) FROM limit_usage WHERE pan = :'pan' "
                + "AND (daily_amount <> 0 OR monthly_amount <> 0)"), 0);
    }

    @Test(description = "TC-004: Возврат: баланс восстановлен, повтор по тому же rrn не возвращает деньги дважды")
    public void rollbackOnlyOnce() {
        String pan = createCard(50_000);
        String rrn = purchase(pan, PURCHASE, "00", null);
        assertBalance(pan, BALANCE - PURCHASE);
        var refund = Map.of("pan", pan, "rrn", rrn, "amount", PURCHASE);
        String path = "/api/cards/{pan}/rollback";
        api().body(refund).post(path, pan).then().statusCode(200);
        assertBalance(pan, BALANCE);
        api().body(refund).post(path, pan).then().statusCode(409);
        assertBalance(pan, BALANCE);
        awaitNotification(pan, rrn, "CardServiceRollbackEvent");
    }

    @Test(description = "TC-005: Покупка проходит при недоступном Bin Lookup")
    public void purchaseWithoutBinLookup() throws Exception {
        String pan = createCard(50_000);
        waitForBinLookup();
        command("docker", "stop", "smp-bin-lookup");
        try {
            purchase(pan, PURCHASE, "00", null);
            assertBalance(pan, BALANCE - PURCHASE);
        } finally {
            command("docker", "start", "smp-bin-lookup");
            waitForBinLookup();
        }
    }

    private static RequestSpecification api() {
        return given().baseUri(GATEWAY).contentType("application/json");
    }

    private static String createCard(int dailyLimit) {
        return api().body(Map.of("bin", "400000", "cardholderName", "PRACTICE SEVEN", "currencyCode", "643",
                        "initialBalance", BALANCE, "dailyLimit", dailyLimit, "monthlyLimit", 500_000))
                .post("/api/cards").then().statusCode(201).extract().path("pan");
    }

    private static void assertBalance(String pan, int expected) {
        double balance = api().queryParam("read", UUID.randomUUID()).get("/api/cards/{pan}", pan).then().statusCode(200)
                .extract().jsonPath().getDouble("availableBalance");
        assertEquals(balance, (double) expected, "availableBalance");
    }

    private static String purchase(String pan, int amount, String code, String reason) {
        String stan = pan.substring(10);
        String terminal = pan.substring(8);
        String status = reason == null ? "APPROVED" : "DECLINED";
        String request = """
                {"mti":"0100","stan":"%s","pan":"%s","processingCode":"000000","amount":%d,"currencyCode":"643",
                 "transmissionDateTime":"%s","terminalId":"%s","terminalType":"POS","merchantId":"MERCH0000000001",
                 "mcc":"5411","acquirerId":"ACQ001"}
                """.formatted(stan, pan, amount, Instant.now(), terminal);
        System.out.printf("PAN=%s STAN=%s amount=%d%n", pan, stan, amount);
        JsonPath reply = api().body(request).post("/api/transactions").then().log().body()
                .statusCode(200).extract().jsonPath();
        assertEquals(reply.getString("stan"), stan);
        assertEquals(reply.getString("status"), status);
        assertEquals(reply.getString("responseCode"), code);
        assertEquals(reply.getString("declineReason"), reason);
        String rrn = reply.getString("rrn");
        String authCode = reply.getString("authCode");
        if (reason == null) {
            assertTrue(rrn != null && rrn.matches("[0-9]{12}"), "rrn");
            assertTrue(authCode != null && authCode.matches("[A-Z0-9]{6}"), "authCode");
        } else {
            assertNull(rrn, "rrn");
            assertNull(authCode, "authCode");
        }
        await().atMost(5, SECONDS).untilAsserted(() -> {
            JsonPath log = api().queryParam("pan", pan).get("/api/transactions/search")
                    .then().statusCode(200).extract().jsonPath();
            assertEquals(log.getInt("total"), 1);
            assertEquals(log.getString("transactions[0].stan"), stan);
            assertEquals(log.getString("transactions[0].terminalId"), terminal);
            assertEquals(log.getDouble("transactions[0].amount"), (double) amount);
            assertEquals(log.getString("transactions[0].status"), status);
            assertEquals(log.getString("transactions[0].declineReason"), reason);
            assertEquals(log.getString("transactions[0].rrn"), rrn);
            assertEquals(log.getString("transactions[0].authCode"), authCode);
        });
        return rrn;
    }

    private static void awaitNotification(String pan, String rrn, String event) {
        await().atMost(12, SECONDS).untilAsserted(() -> assertEquals(count(pan,
                "SELECT count(*) FROM card_notifications WHERE payload->>'pan' = :'pan' "
                        + "AND payload->>'rrn' = :'rrn' AND event_type = :'event'",
                "--set=rrn=" + rrn, "--set=event=" + event), 1));
    }

    private static int count(String pan, String sql, String... filters) throws IOException, InterruptedException {
        var args = new ArrayList<>(List.of("docker", "exec", "smp-postgres", "sh", "-c",
                "sql=$1; shift; printf '%s\\n' \"$sql\" | psql -XAtq -v ON_ERROR_STOP=1 "
                        + "-U \"$POSTGRES_USER\" -d \"$POSTGRES_DB\" \"$@\"", "query", sql, "--set=pan=" + pan));
        args.addAll(List.of(filters));
        return Integer.parseInt(command(args.toArray(String[]::new)));
    }

    private static String command(String... args) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(process.waitFor(), 0, output);
        return output;
    }

    private static void waitForBinLookup() {
        await().atMost(60, SECONDS).ignoreExceptions().until(() ->
                given().baseUri(BIN_LOOKUP).get("/api/bin/400000").statusCode() == 200);
    }
}
