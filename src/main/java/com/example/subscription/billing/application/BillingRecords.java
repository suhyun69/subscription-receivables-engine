package com.example.subscription.billing.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.ServicePeriod;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 저장된 회차와 청구 문서를 읽는다. 다른 모듈을 부르지 않아 어느 모듈이든 주입받을 수 있다. */
@Repository
class BillingRecords implements BillingQueries {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    BillingRecords(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public BillingCycle cycle(CycleId id) {
        return cycles("WHERE id = ?", id.value()).stream().findFirst()
                .orElseThrow(() -> notFound("회차를 찾을 수 없다"));
    }

    Optional<BillingCycle> cycleByNumber(SubscriptionId subscriptionId, int cycleNumber) {
        return cycles("WHERE subscription_id = ? AND cycle_number = ?", subscriptionId.value(), cycleNumber)
                .stream().findFirst();
    }

    @Override
    public Optional<BillingCycle> finalizedCycleOn(SubscriptionId subscriptionId, LocalDate date) {
        return cycles("""
                WHERE subscription_id = ? AND status = 'FINALIZED' AND service_start <= ? AND service_end > ?""",
                subscriptionId.value(), date, date).stream().findFirst();
    }

    @Override
    @TlaVariable({"R02.cycles", "R03.cyc"})
    public List<BillingCycle> cyclesOf(SubscriptionId subscriptionId) {
        return cycles("WHERE subscription_id = ? ORDER BY cycle_number", subscriptionId.value());
    }

    @Override
    public int countDiscountedCycles(SubscriptionId subscriptionId, PolicyVersionId discountPolicyId) {
        // 어느 할인을 셌는지는 원본 청구의 산정 근거에 있다. 원본만 보므로 재발행은 세지 않는다.
        return jdbc.sql("""
                SELECT count(*) FROM billing_cycles c
                JOIN invoices i ON i.cycle_id = c.id AND i.kind = 'ORIGINAL'
                JOIN pricing_snapshots s ON s.id = i.snapshot_id
                WHERE c.subscription_id = ? AND c.discount_ordinal IS NOT NULL
                  AND s.input ->> 'discountPolicyId' = ?""")
                .params(subscriptionId.value(), discountPolicyId.value().toString()).query(Integer.class).single();
    }

    @Override
    public Invoice invoice(InvoiceId id) {
        return invoices("i.id = ?", id.value()).stream().findFirst()
                .orElseThrow(() -> notFound("청구 문서를 찾을 수 없다"));
    }

    @Override
    @TlaVariable({"R01.invoices", "R03.inv", "R07.invoice"})
    public List<Invoice> invoicesOf(CycleId cycleId) {
        return invoices("i.cycle_id = ?", cycleId.value());
    }

    @Override
    public Optional<Invoice> effectiveInvoice(CycleId cycleId) {
        return invoices("""
                i.cycle_id = ? AND i.kind IN ('ORIGINAL', 'REPLACEMENT')
                AND NOT EXISTS (SELECT 1 FROM invoices v WHERE v.voids_id = i.id)""", cycleId.value())
                .stream().findFirst();
    }

    /** 확정할 때 쓴 값. 추가 청구와 차감처럼 항목만 있는 문서면 비어 있다. */
    Optional<JsonNode> basis(InvoiceId id) {
        return jdbc.sql("SELECT s.input::text FROM invoices i JOIN pricing_snapshots s ON s.id = i.snapshot_id WHERE i.id = ?")
                .param(id.value()).query(String.class).optional().map(json::readTree);
    }

    private List<BillingCycle> cycles(String condition, Object... params) {
        return jdbc.sql("SELECT * FROM billing_cycles " + condition).params(params)
                .query((row, number) -> mapCycle(row)).list();
    }

    private static BillingCycle mapCycle(ResultSet row) throws SQLException {
        var plan = new CyclePlan(row.getInt("cycle_number"),
                new ServicePeriod(date(row, "service_start"), date(row, "service_end")),
                new ServicePeriod(date(row, "reference_start"), date(row, "reference_end")),
                row.getString("kind").equals("STUB"), date(row, "billing_date"), date(row, "due_date"),
                date(row, "collection_date"));
        return new BillingCycle(new CycleId(row.getObject("id", UUID.class)),
                new SubscriptionId(row.getObject("subscription_id", UUID.class)), plan,
                row.getObject("discount_ordinal", Integer.class), date(row, "finalized_on"), row.getLong("version"));
    }

    private List<Invoice> invoices(String condition, Object... params) {
        Map<UUID, List<InvoiceLine>> lines = new HashMap<>();
        jdbc.sql("SELECT l.* FROM invoice_lines l JOIN invoices i ON i.id = l.invoice_id WHERE " + condition
                + " ORDER BY l.invoice_id, l.line_no").params(params)
                .query((ResultSet row) -> {
                    lines.computeIfAbsent(row.getObject("invoice_id", UUID.class), id -> new ArrayList<>()).add(mapLine(row));
                });
        // 한 거래에서 만든 문서는 시각이 같다. 문서 번호는 만든 순서로 커진다.
        return jdbc.sql("SELECT i.* FROM invoices i WHERE " + condition + " ORDER BY i.created_at, i.document_no")
                .params(params)
                .query((row, number) -> mapInvoice(row, lines.getOrDefault(row.getObject("id", UUID.class), List.of())))
                .list();
    }

    private static InvoiceLine mapLine(ResultSet row) throws SQLException {
        return new InvoiceLine(InvoiceLine.Type.valueOf(row.getString("type")), Money.won(row.getLong("amount")),
                row.getObject("quantity_days", Integer.class), row.getObject("denominator_days", Integer.class),
                row.getString("description"));
    }

    private static Invoice mapInvoice(ResultSet row, List<InvoiceLine> lines) throws SQLException {
        return new Invoice(invoiceId(row, "id"), new CycleId(row.getObject("cycle_id", UUID.class)),
                row.getString("document_no"), Invoice.Kind.valueOf(row.getString("kind")), Money.won(row.getLong("amount")),
                date(row, "due_date"), invoiceId(row, "root_id"), invoiceId(row, "voids_id"), invoiceId(row, "replaces_id"),
                row.getString("reason"), date(row, "issued_on"), List.copyOf(lines));
    }

    private static InvoiceId invoiceId(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, UUID.class);
        return value == null ? null : new InvoiceId(value);
    }

    private static LocalDate date(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDate.class);
    }

    private static BusinessException notFound(String message) {
        return new BusinessException(ErrorCode.NOT_FOUND, message);
    }
}
