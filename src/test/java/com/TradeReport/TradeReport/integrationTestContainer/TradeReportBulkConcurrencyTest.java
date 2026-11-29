package com.TradeReport.TradeReport.integrationTestContainer;

import com.TradeReport.TradeReport.DTO.CreateNewReport;
import com.TradeReport.TradeReport.DTO.CreateNewReportResponse;
import com.TradeReport.TradeReport.service.TradeReportService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Bulk create under concurrency, against a real Postgres (the unique index and its lock waits only exist there).
 *
 * Two batches with the SAME keys in OPPOSITE order used to be able to deadlock: each held a key the other
 * wanted. Inserting in a fixed key order removes the circular wait, so the loser now simply waits for the
 * winner to commit and then gets a unique violation (a 409), never a deadlock (a 500).
 */
@SpringBootTest
@Import(PostgresTestConfig.class)
@ActiveProfiles("pg")
class TradeReportBulkConcurrencyTest {

    private static final int BATCH_SIZE = 300;
    private static final int ROUNDS = 5;

    @Autowired TradeReportService service;
    @Autowired JdbcTemplate jdbc;

    private static List<CreateNewReport> batch(String firm, List<Integer> numbers, String user) {
        List<CreateNewReport> reports = new ArrayList<>();
        for (int n : numbers) {
            reports.add(new CreateNewReport(BigDecimal.TEN, firm, String.format("REF-%04d", n), user));
        }
        return reports;
    }

    @Test
    void overlappingBatchesInOppositeOrderNeverDeadlock() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                String firm = "bulk-race-" + UUID.randomUUID();
                List<Integer> forward = new ArrayList<>();
                for (int i = 0; i < BATCH_SIZE; i++) forward.add(i);
                List<Integer> backward = new ArrayList<>(forward);
                Collections.reverse(backward);

                CountDownLatch go = new CountDownLatch(1);
                Future<List<CreateNewReportResponse>> a = pool.submit(() -> {
                    go.await();
                    return service.createNewReportBulk(batch(firm, forward, "a"));
                });
                Future<List<CreateNewReportResponse>> b = pool.submit(() -> {
                    go.await();
                    return service.createNewReportBulk(batch(firm, backward, "b"));
                });
                go.countDown();

                int succeeded = 0;
                for (Future<List<CreateNewReportResponse>> f : List.of(a, b)) {
                    try {
                        f.get();
                        succeeded++;
                    } catch (ExecutionException e) {
                        // The loser must lose cleanly on the unique index, not on a deadlock.
                        assertInstanceOf(DataIntegrityViolationException.class, e.getCause(),
                                "round " + round + ": the losing batch failed with " + e.getCause());
                    }
                }

                assertEquals(1, succeeded, "round " + round + ": exactly one batch should win");
                Integer rows = jdbc.queryForObject(
                        "select count(*) from trade_report where firm = ?", Integer.class, firm);
                assertEquals(BATCH_SIZE, rows, "round " + round + ": the winner's reports, and nothing from the loser");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void resultsComeBackInRequestOrderAndEachEventKeepsItsOwnUser() {
        String firm = "bulk-order-" + UUID.randomUUID();
        List<CreateNewReport> request = List.of(
                new CreateNewReport(BigDecimal.ONE, firm, "REF-C", "user-for-c"),
                new CreateNewReport(BigDecimal.ONE, firm, "REF-A", "user-for-a"),
                new CreateNewReport(BigDecimal.ONE, firm, "REF-B", "user-for-b"));

        List<CreateNewReportResponse> response = service.createNewReportBulk(request);

        // Same order as the request, even though the keys are not sorted.
        assertEquals(List.of("REF-C", "REF-A", "REF-B"),
                response.stream().map(CreateNewReportResponse::tradeRefID).toList());

        // Each outbox event carries the user of its own request item.
        for (CreateNewReport item : request) {
            String user = jdbc.queryForObject(
                    "select changed_by from outbox_event where firm = ? and trade_ref_id = ?",
                    String.class, firm, item.tradeRefId());
            assertEquals(item.user(), user, "user for " + item.tradeRefId());
        }
    }
}
