package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.MessageStore.AttachmentIn;
import br.com.intergado.purchases.MessageStore.AttachmentKind;
import br.com.intergado.purchases.MessageStore.EventType;
import br.com.intergado.purchases.MessageStore.MessageIn;
import java.nio.file.Path;
import java.time.Instant;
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

class CaseServiceTest {
    static final String GROUP = "120363000000000001@g.us";
    static final String OPERATOR = "op@example.com";
    @TempDir Path dir;
    JdbcTemplate jdbc;
    MessageStore messages;
    CaseService cases;

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db"), true));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(jdbc.getDataSource());
        messages = new MessageStore(jdbc);
        cases = new CaseService(jdbc, JsonMapper.builder().build(), messages, new ApproverService(jdbc), new DuplicateService(jdbc));
        messages.saveChat("evolution", GROUP, "Pagamentos", true, "admin@example.com");
        jdbc.update("INSERT INTO users (email, role) VALUES (?, 'OPERADOR'), ('inativo@example.com', 'OPERADOR')", OPERATOR);
        jdbc.update("UPDATE users SET active = 0 WHERE email = 'inativo@example.com'");
    }

    long message(String externalId, EventType type, String text, AttachmentIn... attachments) {
        return messages.ingest(new MessageIn("evolution", "5591999990000", GROUP, externalId, null, type, "5591988880000@s.whatsapp.net",
            "Heloísa", null, false, null, Instant.parse("2026-12-01T12:00:00Z"), null, text, List.of(attachments), "{}")).id();
    }

    static Map<String, String> payment(String amount) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("description", "Conserto da cerca");
        fields.put("amount", amount);
        fields.put("payee", "José Cercas");
        fields.put("destination", "Santa Cruz");
        return fields;
    }

    @Test
    void draftWithMissingDataSaysWhatIsMissing() {
        var created = cases.create("payment", Map.of("description", "Boleto da obra", "amount", ""), null, null, List.of(), OPERATOR);
        var summary = created.summary();
        assertEquals("AP-001", summary.code());
        assertEquals("AWAITING_DATA", summary.status());
        assertEquals("Falta valor, favorecido, destino / base", summary.pending().get(0).detail());
        assertEquals(Map.of("description", "Boleto da obra"), summary.fields(), "blank values are not stored");
        assertEquals("Criação do caso", created.versions().get(0).reason());
    }

    @Test
    void completeCaseWaitsForADecision() {
        var summary = cases.create("PAYMENT", payment("1.250,5"), "Pedido no grupo", OPERATOR, List.of(), OPERATOR).summary();
        assertEquals("AWAITING_DECISION", summary.status());
        assertEquals("1250.50", summary.fields().get("amount"));
        assertEquals(OPERATOR, summary.assignee());
        assertEquals(List.of("AWAITING_DECISION"), summary.pending().stream().map(CaseService.Pending::code).toList());
    }

    @Test
    void invalidInputIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> cases.create("PAYMENT", payment("-10"), null, null, List.of(), OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> cases.create("PAYMENT", payment("10,999"), null, null, List.of(), OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> cases.create("PAYMENT", Map.of("dueDate", "31/12/2026"), null, null, List.of(), OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> cases.create("PAYMENT", Map.of("supplier", "x"), null, null, List.of(), OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> cases.create("HERD", Map.of(), null, null, List.of(), OPERATOR), "flow 2 has no fields yet");
        assertThrows(IllegalArgumentException.class, () -> cases.create("PAYMENT", Map.of(), null, "inativo@example.com", List.of(), OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> cases.create("PAYMENT", Map.of(), null, null, List.of(999L), OPERATOR));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM cases", Integer.class));
    }

    @Test
    void correctionsAddVersionsAndKeepTheOldOnes() {
        long id = cases.create("PAYMENT", payment("1200"), null, null, List.of(), OPERATOR).summary().id();
        assertThrows(IllegalArgumentException.class, () -> cases.update(id, 1, payment("1250"), " ", null, OPERATOR), "reason required");
        var updated = cases.update(id, 1, payment("1250"), "Valor corrigido no boleto", null, OPERATOR);
        assertEquals(2, updated.summary().version());
        assertEquals(List.of(2, 1), updated.versions().stream().map(CaseService.Version::version).toList());
        assertEquals("1200.00", updated.versions().get(1).fields().get("amount"));
        assertEquals("1250.00", updated.summary().fields().get("amount"));

        var same = cases.update(id, 2, payment("1250.00"), null, null, OPERATOR);
        assertEquals(2, same.summary().version(), "unchanged fields add no version");
        var assigned = cases.update(id, 2, payment("1250"), null, OPERATOR, OPERATOR);
        assertEquals(2, assigned.summary().version(), "assignee alone adds no version");
        assertEquals(OPERATOR, assigned.summary().assignee());

        var stale = assertThrows(ResponseStatusException.class, () -> cases.update(id, 1, payment("1300"), "outra", null, OPERATOR));
        assertEquals(HttpStatus.CONFLICT, stale.getStatusCode());
    }

    @Test
    void linkedMessagesLeaveTheInboxWithTheirEditsAndCanBeUnlinked() {
        long original = message("ABC", EventType.NEW, "Boleto R$ 1.200");
        long edit = message("ABC", EventType.EDIT, "Boleto R$ 1.250");
        long other = message("DEF", EventType.NEW, "Bom dia");
        assertEquals(3, messages.list(null, true, 100).size());

        var created = cases.create("PAYMENT", payment("1250"), null, null, List.of(original), OPERATOR);
        assertEquals(1, created.summary().messageCount());
        assertEquals(List.of(original, edit), created.messages().stream().map(MessageStore.MessageEvent::id).toList(),
            "the edit of a linked message is evidence too");
        assertEquals(List.of(other), messages.list(null, true, 100).stream().map(MessageStore.MessageEvent::id).toList());
        assertEquals(List.of(created.summary().id()), messages.list(null, false, 100).stream()
            .filter(m -> m.id() == edit).findFirst().orElseThrow().caseIds());
        assertEquals("Pagamentos", created.messages().get(0).chatName());

        long id = created.summary().id();
        assertEquals(1, cases.link(id, List.of(edit), OPERATOR).summary().messageCount(), "same message, no second link");

        var unlinked = cases.unlink(id, edit, OPERATOR);
        assertEquals(0, unlinked.summary().messageCount());
        assertTrue(unlinked.messages().isEmpty());
        assertEquals(3, messages.list(null, true, 100).size(), "back in the inbox");
        assertEquals(OPERATOR, jdbc.queryForObject("SELECT unlinked_by FROM case_messages WHERE case_id = ?", String.class, id),
            "the link stays as history");

        assertEquals(1, cases.link(id, List.of(original), OPERATOR).summary().messageCount());
        assertNull(jdbc.queryForObject("SELECT unlinked_at FROM case_messages WHERE case_id = ?", String.class, id));
        assertThrows(ResponseStatusException.class, () -> cases.unlink(id, other, OPERATOR));
    }

    @Test
    void oneMessageCanSupportTwoCases() {
        long shared = message("ABC", EventType.NEW, "Dois boletos");
        long first = cases.create("PAYMENT", payment("100"), null, null, List.of(shared), OPERATOR).summary().id();
        long second = cases.create("PAYMENT", payment("200"), null, null, List.of(shared), OPERATOR).summary().id();
        assertEquals(List.of(first, second), messages.list(null, false, 10).get(0).caseIds());
    }

    @Test
    void attachmentProblemsShowAsPending() {
        var pdf = new AttachmentIn(AttachmentKind.DOCUMENT, "application/pdf", "b.pdf", null, "ref", null);
        long withMedia = message("ABC", EventType.NEW, "Boleto", pdf, pdf);
        long id = cases.create("PAYMENT", payment("100"), null, null, List.of(withMedia), OPERATOR).summary().id();
        List<Long> attachments = jdbc.queryForList("SELECT id FROM attachments ORDER BY id", Long.class);
        messages.mediaFailed(attachments.get(0), "Conector: fora do ar", null);
        var pending = cases.get(id).summary().pending();
        assertEquals(List.of("MEDIA_FAILED", "MEDIA_PENDING", "AWAITING_DECISION"), pending.stream().map(CaseService.Pending::code).toList());
        assertEquals("1 anexo(s) com falha no download", pending.get(0).detail());
        assertEquals(List.of("MEDIA_FAILED", "MEDIA_PENDING", "AWAITING_DECISION"),
            cases.list(null, null).get(0).pending().stream().map(CaseService.Pending::code).toList());
    }

    @Test
    void listFiltersByTypeAndStatus() {
        cases.create("PAYMENT", payment("100"), null, null, List.of(), OPERATOR);
        cases.create("PAYMENT", Map.of("description", "x"), null, null, List.of(), OPERATOR);
        assertEquals(2, cases.list("PAYMENT", null).size());
        assertEquals(1, cases.list(null, "AWAITING_DATA").size());
        assertEquals(0, cases.list("HERD", null).size());
    }
}
