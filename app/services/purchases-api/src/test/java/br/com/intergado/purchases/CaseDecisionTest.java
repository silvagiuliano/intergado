package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.CaseService.DecisionInput;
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

/** The validation rule (approval in force + review of the current version) and the approval matrix warnings. */
class CaseDecisionTest {
    static final String GROUP = "120363000000000001@g.us";
    static final String OPERATOR = "op@example.com";
    static final String AUGUSTO = "5591977770000@s.whatsapp.net";
    @TempDir Path dir;
    JdbcTemplate jdbc;
    MessageStore messages;
    ApproverService approvers;
    CaseService cases;

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db"), true));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(jdbc.getDataSource());
        messages = new MessageStore(jdbc);
        approvers = new ApproverService(jdbc);
        cases = new CaseService(jdbc, JsonMapper.builder().build(), messages, approvers, new DuplicateService(jdbc));
        messages.saveChat("evolution", GROUP, "Pagamentos", true, "admin@example.com");
    }

    static Map<String, String> payment(String amount, String destination) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("description", "Conserto da cerca");
        fields.put("amount", amount);
        fields.put("payee", "José Cercas");
        fields.put("destination", destination);
        return fields;
    }

    long message(String id, String sender, String name, String text) {
        return messages.ingest(new MessageIn("evolution", "5591999990000@s.whatsapp.net", GROUP, id, null, EventType.NEW, sender, name,
            null, false, null, Instant.parse("2026-12-01T12:00:00Z"), null, text, List.of(), "{}")).id();
    }

    long newCase(String amount, Long... messageIds) {
        return cases.create("PAYMENT", payment(amount, "Santa Cruz"), null, null, List.of(messageIds), OPERATOR).summary().id();
    }

    CaseService.Detail decide(long id, int version, String result, String author) {
        return cases.decide(id, new DecisionInput(version, result, null, author, null, null, null), OPERATOR);
    }

    static List<String> codes(CaseService.Summary summary) {
        return summary.pending().stream().map(CaseService.Pending::code).toList();
    }

    @Test
    void approvalAndReviewOfTheSameVersionValidate() {
        long id = newCase("1200");
        assertEquals("AWAITING_DECISION", cases.get(id).summary().status());

        var reviewedFirst = cases.review(id, 1, "Conferi com o boleto", OPERATOR).summary();
        assertEquals("AWAITING_DECISION", reviewedFirst.status(), "a review alone is not a decision");

        var approved = decide(id, 1, "APPROVED", "Augusto");
        assertEquals("VALIDATED", approved.summary().status());
        assertEquals("Augusto", approved.summary().decision().authorName());
        assertEquals("AUTHORIZE_PAYMENT", approved.summary().decision().action());
        assertEquals(OPERATOR, approved.summary().review().reviewedBy());
        assertEquals(List.of("DECISION_WARNING"), codes(approved.summary()), "matrix empty: warning, not a block");

        var twice = assertThrows(ResponseStatusException.class, () -> cases.review(id, 1, null, "outro@example.com"));
        assertEquals(HttpStatus.CONFLICT, twice.getStatusCode());
    }

    @Test
    void approvalWithoutReviewWaitsForReview() {
        long id = newCase("1200");
        var summary = decide(id, 1, "APPROVED", "Augusto").summary();
        assertEquals("AWAITING_REVIEW", summary.status());
        assertEquals("Aprovado por Augusto; falta a revisão da versão 1",
            summary.pending().stream().filter(p -> p.code().equals("AWAITING_REVIEW")).findFirst().orElseThrow().detail());
    }

    @Test
    void incompleteRecordIsNeverValidated() {
        long id = cases.create("PAYMENT", Map.of("description", "Boleto", "amount", "100"), null, null, List.of(), OPERATOR).summary().id();
        assertEquals("AWAITING_DATA", decide(id, 1, "APPROVED", "Augusto").summary().status(), "a decision may come before the data");
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, () -> cases.review(id, 1, null, OPERATOR)).getStatusCode());
    }

    @Test
    void changeOfValueNeedsANewDecisionAndAnyChangeANewReview() {
        long id = newCase("1200");
        decide(id, 1, "APPROVED", "Augusto");
        cases.review(id, 1, null, OPERATOR);

        Map<String, String> withDueDate = payment("1200", "Santa Cruz");
        withDueDate.put("dueDate", "2026-12-10");
        var v2 = cases.update(id, 1, withDueDate, "Vencimento informado", null, OPERATOR).summary();
        assertEquals("AWAITING_REVIEW", v2.status(), "same value and scope: the approval holds, the review does not");
        assertEquals(1, v2.decision().version());

        var v3 = cases.update(id, 2, payment("1250", "Santa Cruz"), "Valor corrigido", null, OPERATOR).summary();
        assertEquals("AWAITING_DECISION", v3.status());
        assertNull(v3.decision());
        assertTrue(v3.pending().get(0).detail().startsWith("Valor ou escopo mudou"));

        var v4 = cases.update(id, 3, payment("1200", "Santa Cruz"), "Voltou ao valor original", null, OPERATOR).summary();
        assertEquals("AWAITING_DECISION", v4.status(), "an old approval does not come back when the value returns");
    }

    @Test
    void refusalIsAnOutcomeAndCancellationReopens() {
        long id = newCase("1200");
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, () -> decide(id, 1, "CANCELLED", "Augusto")).getStatusCode());

        var refused = decide(id, 1, "REFUSED", "Augusto").summary();
        assertEquals("REFUSED", refused.status());
        assertTrue(refused.pending().isEmpty());

        var cancelled = decide(id, 1, "CANCELLED", "Augusto").summary();
        assertEquals("AWAITING_DECISION", cancelled.status());
        assertEquals("Decisão cancelada; falta nova decisão", cancelled.pending().get(0).detail());
        assertEquals(List.of("CANCELLED", "REFUSED"), cases.get(id).decisions().stream().map(CaseService.Decision::result).toList(),
            "history keeps every decision, newest first");
    }

    @Test
    void decisionsAndReviewsRefuseAStaleVersion() {
        long id = newCase("1200");
        cases.update(id, 1, payment("1300", "Santa Cruz"), "Valor novo", null, OPERATOR);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, () -> decide(id, 1, "APPROVED", "Augusto")).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, () -> cases.review(id, 1, null, OPERATOR)).getStatusCode());
        assertThrows(IllegalArgumentException.class, () -> decide(id, 2, "MAYBE", "Augusto"));
        assertThrows(IllegalArgumentException.class, () -> decide(id, 2, "APPROVED", null), "someone must have decided");
    }

    @Test
    void evidenceMessageGivesAuthorAndTimeAndMustBeLinked() {
        long answer = message("A1", AUGUSTO, "Augusto", "Pode pagar.");
        long loose = message("A2", AUGUSTO, "Augusto", "Outra coisa");
        long id = newCase("1200", answer);
        assertThrows(IllegalArgumentException.class,
            () -> cases.decide(id, new DecisionInput(1, "APPROVED", null, null, loose, null, null), OPERATOR));
        var decision = cases.decide(id, new DecisionInput(1, "APPROVED", null, null, answer, null, "Resposta no grupo"), OPERATOR)
            .summary().decision();
        assertEquals("Augusto", decision.authorName());
        assertEquals("5591977770000", decision.authorPhone());
        assertEquals(answer, decision.evidenceMessageId());
        assertEquals("2026-12-01T12:00:00.000Z", decision.decidedAt());
        assertEquals(OPERATOR, decision.recordedBy());
    }

    @Test
    void competenceIsCheckedAgainstTheMatrixByPhone() {
        // Phone without the ninth digit: WhatsApp ids sometimes come like that.
        approvers.save(null, new ApproverService.Input("Augusto", "559177770000", null, "PAYMENT", null, "5000", true), "admin");
        approvers.save(null, new ApproverService.Input("Heloísa", "5591988880000", null, "PAYMENT", "obra", null, true), "admin");
        long augusto = message("A1", AUGUSTO, "Augusto", "Pode pagar.");
        long heloisa = message("H1", "5591988880000@s.whatsapp.net", "Heloísa", "Autorizado.");

        long small = newCase("1200", augusto, heloisa);
        var ok = cases.decide(small, new DecisionInput(1, "APPROVED", null, null, augusto, null, null), OPERATOR).summary();
        assertEquals("MATCH", ok.decision().competence());
        assertEquals("Dentro da alçada: qualquer destino, até R$ 5.000,00.", ok.decision().competenceNote());
        assertEquals(List.of("AWAITING_REVIEW"), codes(ok), "inside the matrix: no warning");

        var outOfScope = cases.decide(small, new DecisionInput(1, "APPROVED", null, null, heloisa, null, null), OPERATOR).summary();
        assertEquals("NO_MATCH", outOfScope.decision().competence());
        assertEquals("Aviso: Heloísa tem alçada para obra, sem limite, fora deste caso.",
            outOfScope.pending().stream().filter(p -> p.code().equals("DECISION_WARNING")).findFirst().orElseThrow().detail());

        long obra = cases.create("PAYMENT", payment("90000", "Obra do galpão"), null, null, List.of(heloisa), OPERATOR).summary().id();
        assertEquals("MATCH", cases.decide(obra, new DecisionInput(1, "APPROVED", null, null, heloisa, null, null), OPERATOR)
            .summary().decision().competence(), "scope matches part of the destination, without accents or case");

        long big = newCase("8000");
        var stranger = decide(big, 1, "APPROVED", "Seu Augusto").summary().decision();
        assertEquals("NO_MATCH", stranger.competence());
        assertEquals("Seu Augusto não está na matriz de alçadas.", stranger.competenceNote());

        long chosenRule = approvers.list().stream().filter(a -> a.name().equals("Augusto")).findFirst().orElseThrow().id();
        var overLimit = cases.decide(big, new DecisionInput(1, "APPROVED", chosenRule, null, null, null, null), OPERATOR).summary().decision();
        assertEquals("NO_MATCH", overLimit.competence(), "R$ 8.000 is above the R$ 5.000 limit");
        assertEquals("Augusto", overLimit.authorName());
    }

    @Test
    void approverRulesAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> approvers.save(null, new ApproverService.Input("Sem contato", null, null, "PAYMENT", null, null, true), "a"));
        assertThrows(IllegalArgumentException.class, () -> approvers.save(null, new ApproverService.Input("X", "123", null, "PAYMENT", null, null, true), "a"));
        assertThrows(IllegalArgumentException.class, () -> approvers.save(null, new ApproverService.Input("X", "5591977770000", null, "OUTRO", null, null, true), "a"));
        var rule = approvers.save(null, new ApproverService.Input(" Augusto ", "+55 (91) 97777-0000", "A@X.COM", "payment", " ", "1.500,5", true), "admin");
        assertEquals("Augusto", rule.name());
        assertEquals("5591977770000", rule.phone());
        assertEquals("a@x.com", rule.email());
        assertNull(rule.scope());
        assertEquals("1500.50", rule.maxAmount());
        var inactive = approvers.save(rule.id(), new ApproverService.Input("Augusto", "5591977770000", null, "PAYMENT", null, null, false), "admin");
        assertTrue(!inactive.active());
        long id = newCase("100");
        assertThrows(IllegalArgumentException.class,
            () -> cases.decide(id, new DecisionInput(1, "APPROVED", rule.id(), null, null, null, null), OPERATOR), "inactive rule");
        assertEquals("NO_MATRIX", decide(id, 1, "APPROVED", "Augusto").summary().decision().competence(), "no active rule left");
    }
}
