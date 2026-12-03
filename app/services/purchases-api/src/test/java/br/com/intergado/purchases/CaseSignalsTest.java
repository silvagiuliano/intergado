package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.CaseService.DecisionInput;
import br.com.intergado.purchases.MessageStore.AttachmentIn;
import br.com.intergado.purchases.MessageStore.AttachmentKind;
import br.com.intergado.purchases.MessageStore.EventType;
import br.com.intergado.purchases.MessageStore.MessageIn;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Step 6: duplicate signals by sha256 and the financial follow-up (launched, paid, written off, reconciled). */
class CaseSignalsTest {
    static final String GROUP = "120363000000000001@g.us";
    static final String OPERATOR = "op@example.com";
    static final String BOLETO = "a".repeat(64);
    @TempDir Path dir;
    JdbcTemplate jdbc;
    MessageStore messages;
    DuplicateService duplicates;
    CaseService cases;
    ExecutionService executions;

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db"), true));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(jdbc.getDataSource());
        messages = new MessageStore(jdbc);
        duplicates = new DuplicateService(jdbc);
        cases = new CaseService(jdbc, JsonMapper.builder().build(), messages, new ApproverService(jdbc), duplicates);
        executions = new ExecutionService(jdbc, cases);
        messages.saveChat("evolution", GROUP, "Pagamentos", true, "admin@example.com");
    }

    long file(String id, String sha256) {
        var pdf = new AttachmentIn(AttachmentKind.DOCUMENT, "application/pdf", "boleto.pdf", null, "ref", sha256);
        return messages.ingest(new MessageIn("evolution", "5591999990000@s.whatsapp.net", GROUP, id, null, EventType.NEW,
            "5591988880000@s.whatsapp.net", "Heloísa", null, false, null, Instant.parse("2026-12-01T12:00:00Z"), null, null,
            List.of(pdf), "{}")).id();
    }

    long text(String id, String body) {
        return messages.ingest(new MessageIn("evolution", "5591999990000@s.whatsapp.net", GROUP, id, null, EventType.NEW,
            "5591977770000@s.whatsapp.net", "Augusto", null, false, null, Instant.parse("2026-12-01T13:00:00Z"), null, body,
            List.of(), "{}")).id();
    }

    static Map<String, String> payment(String amount) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("description", "Conserto da cerca");
        fields.put("amount", amount);
        fields.put("payee", "José Cercas");
        fields.put("destination", "Santa Cruz");
        return fields;
    }

    long newCase(Long... messageIds) {
        return cases.create("PAYMENT", payment("1250"), null, null, List.of(messageIds), OPERATOR).summary().id();
    }

    static List<String> codes(CaseService.Summary summary) {
        return summary.pending().stream().map(CaseService.Pending::code).toList();
    }

    ExecutionService.Input step(int version, String kind, String reference, Long evidence, String note) {
        return new ExecutionService.Input(version, kind, "2026-12-01", "Heloísa", reference, evidence, note);
    }

    @Test
    void sameFileInTwoCasesIsFlaggedOnBothUntilSomeoneChecks() {
        long first = newCase(file("M1", BOLETO));
        long resent = file("M2", BOLETO);
        assertEquals(List.of("AP-001"), messages.list(null, true, 10).get(0).attachments().get(0).sameFileCases().stream()
            .map(MessageStore.CaseRef::code).toList(), "the inbox warns before a second case is created");
        long second = newCase(resent);
        file("M3", "b".repeat(64));

        var a = cases.get(first).summary();
        assertEquals("O arquivo boleto.pdf também está em AP-002; confira se é a mesma despesa",
            a.pending().stream().filter(p -> p.code().equals("DUPLICATE_FILE")).findFirst().orElseThrow().detail());
        assertEquals("AWAITING_DECISION", a.status(), "a signal never replaces the status");
        assertTrue(codes(cases.get(second).summary()).contains("DUPLICATE_FILE"));

        assertThrows(IllegalArgumentException.class, () -> duplicates.review(first, BOLETO, second, " ", OPERATOR));
        duplicates.review(first, BOLETO, second, "Duas parcelas, boletos iguais por erro do fornecedor", OPERATOR);
        assertTrue(!codes(cases.get(first).summary()).contains("DUPLICATE_FILE"));
        assertTrue(!codes(cases.get(second).summary()).contains("DUPLICATE_FILE"), "checked for both cases");
        assertEquals(OPERATOR, cases.get(second).summary().flags().get(0).reviewedBy());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> duplicates.review(second, BOLETO, first, "de novo", OPERATOR)).getStatusCode());
    }

    @Test
    void sameFileSentTwiceInOneCaseIsFlaggedAndUnlinkingClearsIt() {
        long m1 = file("M1", BOLETO);
        long m2 = file("M2", BOLETO);
        long id = newCase(m1, m2);
        var pending = cases.get(id).summary().pending();
        assertTrue(pending.stream().anyMatch(p -> p.detail().equals("O arquivo boleto.pdf foi enviado mais de uma vez neste caso; confira se é reenvio")));
        assertEquals(id, cases.get(id).summary().flags().get(0).otherCaseId());

        cases.unlink(id, m2, OPERATOR);
        assertTrue(cases.get(id).summary().flags().isEmpty(), "computed from the links, nothing stored to clean");
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
            () -> duplicates.review(id, BOLETO, null, "Reenvio", OPERATOR)).getStatusCode());
    }

    @Test
    void oneMessageInTwoCasesIsFlaggedButTheSameMessageTwiceInACaseIsNot() {
        long shared = file("M1", BOLETO);
        long id = newCase(shared);
        assertTrue(cases.get(id).summary().flags().isEmpty());
        newCase(shared);
        assertEquals(1, cases.get(id).summary().flags().size());
    }

    @Test
    void executionStepsNeedEvidenceAndHaveNoFixedOrder() {
        long proof = text("P1", "Paguei, segue comprovante");
        long id = newCase(proof);
        cases.decide(id, new DecisionInput(1, "APPROVED", null, "Augusto", null, null, null), OPERATOR);
        cases.review(id, 1, null, OPERATOR);

        assertThrows(IllegalArgumentException.class, () -> executions.record(id, step(1, "PAID", null, null, null), OPERATOR), "no evidence");
        assertThrows(IllegalArgumentException.class, () -> executions.record(id, step(1, "SENT", "x", null, null), OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> executions.record(id,
            new ExecutionService.Input(1, "PAID", LocalDate.now(ExecutionService.ZONE).plusDays(1).toString(), "Heloísa", "x", null, null), OPERATOR));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> executions.record(id, step(2, "PAID", "x", null, null), OPERATOR)).getStatusCode());

        // Paid before the Realtec entry: allowed.
        var paid = executions.record(id, step(1, "PAID", null, proof, null), OPERATOR);
        assertEquals(List.of("PAID"), List.copyOf(paid.summary().execution().keySet()));
        var launched = executions.record(id, step(1, "LAUNCHED", "Realtec 4471", null, null), OPERATOR);
        assertEquals(List.of("LAUNCHED", "PAID"), List.copyOf(launched.summary().execution().keySet()));
        assertEquals("VALIDATED", launched.summary().status());
        assertEquals(List.of("DECISION_WARNING"), codes(launched.summary()), "no execution warning once validated");

        long wrong = launched.executions().get(0).id();
        var voided = executions.voidEvent(id, wrong, "Número de outro lançamento", OPERATOR);
        assertEquals(List.of("PAID"), List.copyOf(voided.summary().execution().keySet()));
        assertEquals(OPERATOR, voided.executions().get(0).voidedBy(), "kept with who undid it");
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> executions.voidEvent(id, wrong, "outra vez", OPERATOR)).getStatusCode());
    }

    @Test
    void executionBeforeValidationNeedsANoteAndShows() {
        long id = newCase();
        assertThrows(IllegalArgumentException.class, () -> executions.record(id, step(1, "PAID", "PIX 123", null, null), OPERATOR));
        var paid = executions.record(id, step(1, "PAID", "PIX 123", null, "Seu Augusto pagou direto"), OPERATOR);
        assertEquals("AWAITING_DECISION", paid.summary().status());
        assertEquals("Execução registrada (pago) sem o caso validado",
            paid.summary().pending().stream().filter(p -> p.code().equals("EXECUTION_WARNING")).findFirst().orElseThrow().detail());
        assertNull(paid.executions().get(0).evidenceMessageId());

        cases.decide(id, new DecisionInput(1, "APPROVED", null, "Seu Augusto", null, null, null), OPERATOR);
        var validated = cases.review(id, 1, null, OPERATOR).summary();
        assertTrue(!codes(validated).contains("EXECUTION_WARNING"));
    }
}
