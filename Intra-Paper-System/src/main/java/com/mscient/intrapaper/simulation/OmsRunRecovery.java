package com.mscient.intrapaper.simulation;

import com.mscient.intrapaper.data.CsvTable;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Reconstructs OMS state from hash-verified completed-run ledgers. */
public final class OmsRunRecovery {
    public record RecoveredState(
            String runId,
            Map<String, OmsOrderState> orderStates,
            Map<String, Integer> reservedUnitsByOrder,
            List<ExecutionEvent> uniqueExecutions,
            int duplicateExecutionEventsIgnored,
            int finalPositionUnits) {
        public RecoveredState {
            Objects.requireNonNull(runId, "runId");
            orderStates = Collections.unmodifiableMap(new TreeMap<>(orderStates));
            reservedUnitsByOrder = Collections.unmodifiableMap(new TreeMap<>(reservedUnitsByOrder));
            uniqueExecutions = List.copyOf(uniqueExecutions);
            if (duplicateExecutionEventsIgnored < 0 || finalPositionUnits < 0) {
                throw new IllegalArgumentException("Recovered OMS counts and position must be non-negative");
            }
        }

        public int totalReservedUnits() {
            return reservedUnitsByOrder.values().stream().reduce(0, Math::addExact);
        }
    }

    private record OrderInfo(String status, String side, int requestedUnits,
            Instant decisionAt, Instant submittedAt, Instant filledAt) { }

    private record OrderTimeline(Map<String, OmsOrderState> states, Map<String, Instant> lastTimes) { }

    private OmsRunRecovery() { }

    /** Verifies the complete artifact manifest before restoring its saved order and execution ledgers. */
    public static RecoveredState restore(Path requestedRunFolder) throws IOException {
        Objects.requireNonNull(requestedRunFolder, "requestedRunFolder");
        RunArtifactVerifier.Verification verification = RunArtifactVerifier.verify(requestedRunFolder);
        Path runFolder = requestedRunFolder.toAbsolutePath().normalize();

        Map<String, OrderInfo> orders = readOrders(runFolder.resolve("orders.csv"));
        OrderTimeline timeline = readOrderStates(runFolder.resolve("order-events.csv"), orders);
        Map<String, OmsOrderState> orderStates = timeline.states();
        ExecutionRestore executions = readExecutions(runFolder.resolve("fills.csv"), orders, timeline);
        int netExecutionPosition = applySettlement(
                runFolder.resolve("settlements.csv"), executions.finalPositionUnits());
        int savedPosition = readFinalPosition(runFolder.resolve("equity.csv"));
        if (netExecutionPosition != savedPosition) {
            throw new IOException("Recovered execution/settlement position " + netExecutionPosition
                    + " does not match saved final equity position " + savedPosition);
        }

        Map<String, Integer> reservations = new TreeMap<>();
        for (Map.Entry<String, OmsOrderState> entry : orderStates.entrySet()) {
            OrderInfo order = orders.get(entry.getKey());
            int executed = executions.executedUnitsByOrder().getOrDefault(entry.getKey(), 0);
            int reserved;
            try {
                reserved = OmsOrderStateMachine.remainingReservationUnits(
                        entry.getValue(), order.requestedUnits(), executed);
            } catch (IllegalArgumentException invalidReservation) {
                throw new IOException("Recovered order quantity/state mismatch for " + entry.getKey(), invalidReservation);
            }
            if (reserved > 0) reservations.put(entry.getKey(), reserved);
        }

        return new RecoveredState(verification.runId(), orderStates, reservations,
                executions.ledger().events(), executions.duplicateEventsIgnored(), savedPosition);
    }

    private static Map<String, OrderInfo> readOrders(Path path) throws IOException {
        CsvTable table = CsvTable.read(path);
        requireExactHeaders(table, "order_id", "decision_timestamp", "submit_timestamp", "fill_timestamp",
                "side", "target_lots", "requested_units", "order_type", "status", "reason");
        Map<String, OrderInfo> orders = new TreeMap<>();
        for (Map<String, String> row : table.rows()) {
            String id = required(row, "order_id");
            String side = required(row, "side");
            if (!side.equals("BUY") && !side.equals("SELL")) throw new IOException("Invalid order side for " + id);
            int requested = parsePositiveInt(row.get("requested_units"), "requested_units");
            String status = required(row, "status");
            Instant decision = parseInstant(row.get("decision_timestamp"), "decision_timestamp");
            Instant submitted = optionalInstant(row.get("submit_timestamp"), "submit_timestamp");
            Instant filled = optionalInstant(row.get("fill_timestamp"), "fill_timestamp");
            if (submitted != null && submitted.isBefore(decision)
                    || filled != null && (submitted == null || filled.isBefore(submitted))) {
                throw new IOException("Recovered order timestamps are impossible for " + id);
            }
            if (orders.putIfAbsent(id, new OrderInfo(status, side, requested, decision, submitted, filled)) != null) {
                throw new IOException("Duplicate order ID in recovered ledger: " + id);
            }
        }
        return orders;
    }

    private static OrderTimeline readOrderStates(Path path,
            Map<String, OrderInfo> orders) throws IOException {
        CsvTable table = CsvTable.read(path);
        requireExactHeaders(table, "timestamp", "order_id", "event", "detail");
        Map<String, OmsOrderState> states = new HashMap<>();
        Map<String, String> lastEventNames = new HashMap<>();
        Map<String, Instant> lastTimes = new HashMap<>();
        for (Map<String, String> row : table.rows()) {
            String id = required(row, "order_id");
            if (id.isEmpty()) continue;
            if (!orders.containsKey(id)) throw new IOException("Order event refers to unknown order: " + id);
            String event = required(row, "event");
            Instant timestamp = parseInstant(row.get("timestamp"), "order-event timestamp");
            Instant previousTime = lastTimes.put(id, timestamp);
            if (previousTime != null && timestamp.isBefore(previousTime)) {
                throw new IOException("Order event time reversed for " + id);
            }
            String previousEvent = lastEventNames.get(id);
            if (event.equals("CREATED")) {
                if (previousEvent != null) throw new IOException("Order has duplicate CREATED events: " + id);
                if (!timestamp.equals(orders.get(id).decisionAt())) throw new IOException("CREATED time differs from order decision: " + id);
                states.put(id, OmsOrderState.CREATED);
            } else {
                if (previousEvent == null) throw new IOException("Order event precedes CREATED: " + id);
                try {
                    SimOrderLifecycle.requireTransition(previousEvent, event);
                    states.put(id, SimOrderLifecycle.toOmsState(event));
                } catch (IllegalArgumentException | IllegalStateException invalidTransition) {
                    throw new IOException("Invalid order transition for " + id + ": "
                            + previousEvent + " -> " + event, invalidTransition);
                }
            }
            lastEventNames.put(id, event);
        }
        if (states.size() != orders.size()) throw new IOException("One or more orders have no lifecycle events");
        for (Map.Entry<String, OrderInfo> order : orders.entrySet()) {
            if (!order.getValue().status().equals(lastEventNames.get(order.getKey()))) {
                throw new IOException("Recovered final order state differs from orders.csv for " + order.getKey());
            }
        }
        return new OrderTimeline(Map.copyOf(states), Map.copyOf(lastTimes));
    }

    private record ExecutionRestore(ExecutionIdempotencyLedger ledger,
            Map<String, Integer> executedUnitsByOrder, int duplicateEventsIgnored, int finalPositionUnits) { }

    private static ExecutionRestore readExecutions(Path path, Map<String, OrderInfo> orders,
            OrderTimeline timeline) throws IOException {
        Map<String, OmsOrderState> orderStates = timeline.states();
        CsvTable table = CsvTable.read(path);
        List<String> priorHeaders = List.of("fill_id", "order_id", "timestamp", "side", "quantity_units",
                "reference_open_price", "fill_price", "modeled_slippage_inr", "fee_inr", "position_units_after");
        List<String> currentHeaders = List.of("fill_id", "order_id", "timestamp", "side", "quantity_units",
                "reference_open_price", "fill_price", "modeled_slippage_inr", "fee_inr", "margin_per_lot_inr",
                "margin_source_reference", "position_units_after");
        List<String> quoteExecutionHeaders = List.of("fill_id", "order_id", "timestamp", "side", "quantity_units",
                "reference_open_price", "fill_price", "modeled_slippage_inr", "fee_inr", "margin_per_lot_inr",
                "margin_source_reference", "position_units_after", "execution_model", "quote_source",
                "quote_sequence", "quote_received_at_utc", "reference_execution_price");
        List<String> quoteAuditHeaders = new ArrayList<>(quoteExecutionHeaders);
        quoteAuditHeaders.addAll(List.of("quote_exchange_timestamp_utc", "quote_age_ms", "quote_receive_age_ms",
                "quote_spread_ticks", "configured_latency_ms", "execution_assumptions_source"));
        if (!table.headers().equals(priorHeaders) && !table.headers().equals(currentHeaders)
                && !table.headers().equals(quoteExecutionHeaders) && !table.headers().equals(quoteAuditHeaders)) {
            throw new IOException("Unexpected CSV schema in recovered execution ledger");
        }
        List<ExecutionEvent> events = new ArrayList<>();
        Map<String, Integer> positionAfterByExecutionId = new HashMap<>();
        for (Map<String, String> row : table.rows()) {
            if (table.headers().equals(quoteAuditHeaders)) verifyQuoteAudit(row);
            String id = required(row, "order_id");
            OrderInfo order = orders.get(id);
            if (order == null) throw new IOException("Execution refers to unknown order: " + id);
            String side = required(row, "side");
            if (!order.side().equals(side)) throw new IOException("Execution side differs from order side: " + id);
            try {
                String executionId = required(row, "fill_id");
                events.add(new ExecutionEvent(executionId, id,
                        parseInstant(row.get("timestamp"), "execution timestamp"),
                        ExecutionEvent.Side.valueOf(side), parsePositiveInt(row.get("quantity_units"), "quantity_units"),
                        new BigDecimal(required(row, "fill_price"))));
                int positionAfter = parseNonNegativeInt(row.get("position_units_after"), "position_units_after");
                Integer priorPositionAfter = positionAfterByExecutionId.putIfAbsent(executionId, positionAfter);
                if (priorPositionAfter != null && priorPositionAfter != positionAfter) {
                    throw new IOException("Duplicate execution ID has conflicting position state: " + executionId);
                }
            } catch (IllegalArgumentException invalidExecution) {
                throw new IOException("Invalid execution record for " + id, invalidExecution);
            }
        }

        ExecutionIdempotencyLedger ledger = new ExecutionIdempotencyLedger();
        int uniqueCount;
        try {
            uniqueCount = ledger.restore(events);
        } catch (IllegalArgumentException | IllegalStateException conflict) {
            throw new IOException("Execution ledger could not be restored", conflict);
        }
        Map<String, Integer> executedUnitsByOrder = new HashMap<>();
        for (ExecutionEvent event : ledger.events()) {
            OrderInfo order = orders.get(event.orderId());
            Instant lastEvent = timeline.lastTimes().get(event.orderId());
            OmsOrderState state = orderStates.get(event.orderId());
            boolean terminal = state == OmsOrderState.FILLED || state == OmsOrderState.CANCELED
                    || state == OmsOrderState.REJECTED || state == OmsOrderState.EXPIRED;
            if (event.timestamp().isBefore(order.decisionAt())
                    || order.submittedAt() == null || event.timestamp().isBefore(order.submittedAt())
                    || terminal && event.timestamp().isAfter(lastEvent)
                    || order.filledAt() != null && !event.timestamp().equals(order.filledAt())
                    || state == OmsOrderState.FILLED && !event.timestamp().equals(lastEvent)) {
                throw new IOException("Execution timestamp disagrees with recovered order lifecycle: " + event.orderId());
            }
            executedUnitsByOrder.merge(event.orderId(), event.quantityUnits(), Math::addExact);
        }
        for (Map.Entry<String, Integer> executed : executedUnitsByOrder.entrySet()) {
            OrderInfo order = orders.get(executed.getKey());
            if (executed.getValue() > order.requestedUnits()) {
                throw new IOException("Executions exceed requested units for order " + executed.getKey());
            }
            OmsOrderState state = orderStates.get(executed.getKey());
            try {
                OmsOrderStateMachine.remainingReservationUnits(state, order.requestedUnits(), executed.getValue());
            } catch (IllegalArgumentException invalidQuantity) {
                throw new IOException("Execution quantity does not agree with final state for " + executed.getKey(),
                        invalidQuantity);
            }
        }
        int units = 0;
        Instant lastExecutionAt = null;
        try {
            for (ExecutionEvent event : ledger.events()) {
                if (lastExecutionAt != null && event.timestamp().isBefore(lastExecutionAt)) {
                    throw new IOException("Recovered unique execution timestamps reverse in journal order");
                }
                lastExecutionAt = event.timestamp();
                units = Math.addExact(units, event.side() == ExecutionEvent.Side.BUY
                        ? event.quantityUnits() : -event.quantityUnits());
                if (units < 0) throw new IOException("Recovered SELL execution exceeds open long units");
                Integer recordedUnits = positionAfterByExecutionId.get(event.executionId());
                if (recordedUnits == null || recordedUnits != units) {
                    throw new IOException("Recovered position after execution differs from fills.csv for "
                            + event.executionId());
                }
            }
        } catch (ArithmeticException overflow) {
            throw new IOException("Recovered position units overflow", overflow);
        }
        return new ExecutionRestore(ledger, Map.copyOf(executedUnitsByOrder),
                events.size() - uniqueCount, units);
    }

    private static void verifyQuoteAudit(Map<String,String> row) throws IOException {
        List<String> auditFields = List.of("quote_exchange_timestamp_utc", "quote_age_ms", "quote_receive_age_ms",
                "quote_spread_ticks", "configured_latency_ms", "execution_assumptions_source");
        if (row.get("execution_model").equals("BAR_NEXT_OPEN")) {
            if (auditFields.stream().anyMatch(field -> !row.get(field).isEmpty())) throw new IOException("Bar fill has quote audit fields");
            return;
        }
        try {
            Instant fill = Instant.parse(row.get("timestamp"));
            Instant received = Instant.parse(row.get("quote_received_at_utc"));
            Instant exchange = Instant.parse(row.get("quote_exchange_timestamp_utc"));
            if (Long.parseLong(row.get("quote_receive_age_ms")) != java.time.Duration.between(received,fill).toMillis()
                    || Long.parseLong(row.get("quote_age_ms")) != java.time.Duration.between(exchange,fill).toMillis()
                    || Long.parseLong(row.get("quote_receive_age_ms")) < 0
                    || Long.parseLong(row.get("quote_spread_ticks")) <= 0
                    || Long.parseLong(row.get("configured_latency_ms")) < 0
                    || !row.get("execution_assumptions_source").matches("CALLER_CONFIG_UNVERIFIED:[0-9a-f]{64}")) {
                throw new IOException("Quote execution audit does not reconcile");
            }
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
            throw new IOException("Malformed quote execution audit",invalid);
        }
    }

    private static int applySettlement(Path path, int netPosition) throws IOException {
        CsvTable table = CsvTable.read(path);
        List<String> previousHeaders = List.of("instrument_id", "settlement_date", "settlement_timestamp", "settlement_kind",
                "settlement_value", "exit_value_per_unit", "position_units_settled", "gross_pnl_inr", "source_reference");
        List<String> currentHeaders = List.of("instrument_id", "settlement_date", "settlement_timestamp", "settlement_kind",
                "settlement_value", "exit_value_per_unit", "position_units_settled", "gross_pnl_inr", "settlement_fees_inr", "source_reference");
        if (!table.headers().equals(previousHeaders) && !table.headers().equals(currentHeaders)) {
            throw new IOException("Unexpected CSV schema in recovered settlement ledger");
        }
        if (table.rows().size() > 1) throw new IOException("More than one settlement in a single-contract run");
        if (table.rows().isEmpty()) return netPosition;
        int settledUnits = parseNonNegativeInt(table.rows().getFirst().get("position_units_settled"), "position_units_settled");
        if (settledUnits != netPosition) throw new IOException("Settlement units do not match reconstructed open position");
        return netPosition - settledUnits;
    }

    private static int readFinalPosition(Path path) throws IOException {
        CsvTable table = CsvTable.read(path);
        requireExactHeaders(table, "timestamp", "session_date", "close", "position_units", "realized_pnl_inr",
                "unrealized_pnl_inr", "fees_paid_inr", "net_pnl_inr", "risk_state");
        if (table.rows().isEmpty()) throw new IOException("Saved equity ledger is empty");
        return parseNonNegativeInt(table.rows().getLast().get("position_units"), "position_units");
    }

    private static void requireExactHeaders(CsvTable table, String... expected) throws IOException {
        if (!table.headers().equals(List.of(expected))) {
            throw new IOException("Unexpected CSV schema in recovered run ledger");
        }
    }

    private static String required(Map<String, String> row, String field) throws IOException {
        String value = row.get(field);
        if (value == null) throw new IOException("Missing ledger field: " + field);
        return value;
    }

    private static int parsePositiveInt(String value, String field) throws IOException {
        int parsed = parseInt(value, field);
        if (parsed < 1) throw new IOException(field + " must be positive");
        return parsed;
    }

    private static int parseNonNegativeInt(String value, String field) throws IOException {
        int parsed = parseInt(value, field);
        if (parsed < 0) throw new IOException(field + " must be non-negative");
        return parsed;
    }

    private static int parseInt(String value, String field) throws IOException {
        try {
            return Integer.parseInt(Objects.requireNonNull(value, field));
        } catch (NumberFormatException | NullPointerException invalid) {
            throw new IOException("Invalid integer in recovered ledger field " + field, invalid);
        }
    }

    private static Instant parseInstant(String value, String field) throws IOException {
        try {
            return Instant.parse(Objects.requireNonNull(value, field));
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid instant in recovered ledger field " + field, invalid);
        }
    }

    private static Instant optionalInstant(String value, String field) throws IOException {
        if (value == null) throw new IOException("Missing ledger field: " + field);
        return value.isEmpty() ? null : parseInstant(value, field);
    }
}
