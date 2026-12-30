package com.openbanking.ingestion.seed;

import com.openbanking.common.TransactionPayload;
import com.openbanking.ingestion.outbox.OutboxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * With no TrueLayer connection, this loads fixture transactions directly into
 * raw_transaction and publishes them through the normal outbox path, so the whole
 * pipeline runs and the dashboard has data. Idempotent: skips if already seeded.
 */
@Component
public class SeedRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SeedRunner.class);

    /** Fixed ids so re-runs are idempotent. The customer ids match DemoLogin in query-api. */
    private record DemoCustomer(UUID id, UUID connectionId, UUID accountId, String accountName, long randomSeed) {}

    private static final List<DemoCustomer> CUSTOMERS = List.of(
            new DemoCustomer(
                    UUID.fromString("a1e00000-0000-0000-0000-000000000001"),
                    UUID.fromString("11111111-1111-1111-1111-111111111111"),
                    UUID.fromString("22222222-2222-2222-2222-222222222222"),
                    "Alex's Current Account", 42),
            new DemoCustomer(
                    UUID.fromString("5a300000-0000-0000-0000-000000000002"),
                    UUID.fromString("33333333-3333-3333-3333-333333333333"),
                    UUID.fromString("44444444-4444-4444-4444-444444444444"),
                    "Sam's Current Account", 7));

    private final JdbcTemplate jdbc;
    private final OutboxWriter outbox;
    private final boolean enabled;

    public SeedRunner(JdbcTemplate jdbc, OutboxWriter outbox,
                      @Value("${app.seed.enabled}") boolean enabled) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.enabled = enabled;
    }

    private record Merchant(String description, String merchantName, int baseMinor) {}

    private static final List<Merchant> MERCHANTS = List.of(
            new Merchant("TESCO STORES 3421", "Tesco", 2400),
            new Merchant("SAINSBURYS S/MKT", "Sainsbury's", 3100),
            new Merchant("ASDA SUPERSTORE", "Asda", 2800),
            new Merchant("LIDL GB LONDON", "Lidl", 1900),
            new Merchant("WAITROSE 421", "Waitrose", 4200),
            new Merchant("TFL TRAVEL CH", "TfL", 550),
            new Merchant("TRAINLINE.COM", "Trainline", 2350),
            new Merchant("UBER *TRIP HELP.UBER", "Uber", 1450),
            new Merchant("AMZN MKTP UK*Z1", "Amazon", 3600),
            new Merchant("ARGOS RETAIL", "Argos", 5400),
            new Merchant("APPLE.COM/BILL", "Apple", 999),
            new Merchant("H&M ONLINE", "H&M", 4500),
            new Merchant("PRET A MANGER", "Pret A Manger", 780),
            new Merchant("MCDONALDS 8841", "McDonald's", 899),
            new Merchant("DELIVEROO LONDON", "Deliveroo", 2650),
            new Merchant("STARBUCKS 291", "Starbucks", 420),
            new Merchant("COSTA COFFEE", "Costa", 385),
            new Merchant("GREGGS 112", "Greggs", 315),
            new Merchant("NANDOS UK", "Nando's", 2450),
            new Merchant("NETFLIX.COM", "Netflix", 1099),
            new Merchant("SPOTIFY UK", "Spotify", 1199),
            new Merchant("BOOTS 1234", "Boots", 1250),
            new Merchant("PUREGYM LTD", "PureGym", 2499),
            new Merchant("LOCAL CORNER SHOP", "Corner Shop", 640),   // no rule -> UNCATEGORIZED
            new Merchant("CASH WITHDRAWAL ATM", null, 4000)          // no rule -> UNCATEGORIZED
    );

    private static final List<Merchant> MONTHLY_BILLS = List.of(
            new Merchant("BRITISH GAS ENERGY", "British Gas", 8900),
            new Merchant("THAMES WATER", "Thames Water", 3400),
            new Merchant("VODAFONE LTD", "Vodafone", 2200)
    );

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!enabled) {
            log.info("Seed disabled");
            return;
        }
        CUSTOMERS.forEach(this::seed);
    }

    private void seed(DemoCustomer customer) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM write_model.raw_transaction WHERE account_id = ?",
                Integer.class, customer.accountId());
        if (count != null && count > 0) {
            log.info("{} already seeded ({} transactions), skipping", customer.accountName(), count);
            return;
        }

        Instant now = Instant.now();
        OffsetDateTime consentExpires = OffsetDateTime.now(ZoneOffset.UTC).plusDays(90);

        jdbc.update("INSERT INTO write_model.bank_connection " +
                        "(id, customer_id, provider_id, status, consent_expires_at, access_token_expires_at) " +
                        "VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                customer.connectionId(), customer.id(), "ob-sandbox", consentExpires, OffsetDateTime.now(ZoneOffset.UTC).plusHours(1));

        jdbc.update("INSERT INTO write_model.account " +
                        "(id, connection_id, truelayer_account_id, display_name, currency, cadence_tier, " +
                        " next_poll_at, settled_watermark, last_successful_poll_at) " +
                        "VALUES (?, ?, ?, ?, 'GBP', 'ACTIVE', now(), ?, now())",
                customer.accountId(), customer.connectionId(), "seed-account", customer.accountName(),
                OffsetDateTime.ofInstant(now, ZoneOffset.UTC));

        jdbc.update("INSERT INTO read_model.account_summary " +
                        "(account_id, customer_id, display_name, currency, connection_status, cadence_tier, " +
                        " last_synced_at, consent_expires_at) " +
                        "VALUES (?, ?, ?, 'GBP', 'ACTIVE', 'ACTIVE', now(), ?)",
                customer.accountId(), customer.id(), customer.accountName(), consentExpires);

        Random rnd = new Random(customer.randomSeed());
        int seq = 0;
        int days = 75;

        for (int d = days; d >= 0; d--) {
            Instant day = now.minus(d, ChronoUnit.DAYS);

            // Monthly salary (income, positive) roughly every 30 days.
            if (d % 30 == 2) {
                seq++;
                emit(customer, seq, day, 250000, "ACME CORP SALARY", "Acme Corp", "SETTLED");
            }
            // Monthly bills near the start of each month window.
            if (d % 30 == 5) {
                for (Merchant bill : MONTHLY_BILLS) {
                    seq++;
                    emit(customer, seq, day, -bill.baseMinor(), bill.description(), bill.merchantName(), "SETTLED");
                }
            }

            int txnsToday = rnd.nextInt(4); // 0..3
            for (int t = 0; t < txnsToday; t++) {
                Merchant m = MERCHANTS.get(rnd.nextInt(MERCHANTS.size()));
                int variance = (int) (m.baseMinor() * (rnd.nextDouble() * 0.4 - 0.2));
                int amount = -(m.baseMinor() + variance);
                // Last two days: leave a couple as PENDING.
                String status = (d <= 1 && t == 0) ? "PENDING" : "SETTLED";
                seq++;
                emit(customer, seq, day, amount, m.description(), m.merchantName(), status);
            }
        }
        log.info("Seeded {} fixture transactions for {}", seq, customer.accountName());
    }

    private void emit(DemoCustomer customer, int seq, Instant bookedAt, long amountMinor,
                      String description, String merchantName, String status) {
        UUID rawId = UUID.randomUUID();
        String dedupKey = "ptx:seed-" + seq;
        String payloadJson = "{\"seededDescription\":\"" + description.replace("\"", "") + "\"}";

        jdbc.update("INSERT INTO write_model.raw_transaction " +
                        "(id, account_id, dedup_key, provider_transaction_id, status, amount_minor, currency, " +
                        " booked_at, description, merchant_name, provider_category, provider_payload, " +
                        " first_seen_at, last_seen_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, 'GBP', ?, ?, ?, NULL, ?::jsonb, now(), now())",
                rawId, customer.accountId(), dedupKey, "seed-" + seq, status, amountMinor,
                OffsetDateTime.ofInstant(bookedAt, ZoneOffset.UTC), description, merchantName, payloadJson);

        outbox.ingested(customer.id(), customer.accountId(), dedupKey,
                new TransactionPayload(amountMinor, "GBP", bookedAt, description,
                        merchantName, null, status, null));
    }
}
