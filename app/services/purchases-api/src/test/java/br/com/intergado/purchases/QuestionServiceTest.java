package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.CaseService.DecisionInput;
import br.com.intergado.purchases.MessageStore.EventType;
import br.com.intergado.purchases.MessageStore.MessageIn;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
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

/** The WhatsApp question: what is sent, where, and how the reply that quotes it reaches the case. */
class QuestionServiceTest {
    static final String GROUP = "120363000000000001@g.us";
    static final String OTHER_GROUP = "120363000000000002@g.us";
    static final String ACCOUNT = "5591999990000@s.whatsapp.net";
    static final String AUGUSTO = "5591977770000@s.whatsapp.net";
    static final String OPERATOR = "op@example.com";
    @TempDir Path dir;
    JdbcTemplate jdbc;
    MessageStore messages;
    CaseService cases;
    FakeEvolution evolution;
    QuestionService questions;

    /** Records the sends; "open" unless a test changes the state. */
    static class FakeEvolution extends EvolutionClient {
        String state = "open";
        String nextId = "3EB0QUESTION1";
        final List<String[]> sent = new ArrayList<>();
        Runnable duringSend = () -> {};

        FakeEvolution() {
            super(null);
        }

        @Override public boolean configured() { return true; }
        @Override public Connection state() { return new Connection("test", state, null, null); }
        @Override public String sendText(String number, String text) {
            sent.add(new String[] {number, text});
            duringSend.run();
            return nextId;
        }
    }

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db"), true));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(jdbc.getDataSource());
        messages = new MessageStore(jdbc);
        cases = new CaseService(jdbc, JsonMapper.builder().build(), messages, new ApproverService(jdbc), new DuplicateService(jdbc));
        evolution = new FakeEvolution();
        questions = new QuestionService(jdbc, cases, messages, evolution);
        messages.saveChat("evolution", GROUP, "Pagamentos", true, "admin@example.com");
        messages.saveChat("evolution", OTHER_GROUP, "Obra", true, "admin@example.com");
        messages.saveChat("evolution", "120363000000000003@g.us", "Antigo", false, "admin@example.com");
    }

    static Map<String, String> payment() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("description", "Conserto da cerca");
        fields.put("amount", "1250");
        fields.put("payee", "José Cercas");
        fields.put("destination", "Santa Cruz");
        fields.put("dueDate", "2026-12-10");
        return fields;
    }

    Long message(String chat, String id, String sender, String name, String quoted, String text) {
        return messages.ingest(new MessageIn("evolution", ACCOUNT, chat, id, null, EventType.NEW, sender, name, null, false, quoted,
            Instant.parse("2026-12-01T12:00:00Z"), null, text, List.of(), "{}")).id();
    }

    long newCase(Long... messageIds) {
        return cases.create("PAYMENT", payment(), null, null, List.of(messageIds), OPERATOR).summary().id();
    }

    static List<String> codes(CaseService.Summary summary) {
        return summary.pending().stream().map(CaseService.Pending::code).toList();
    }

    @Test
    void previewSuggestsTheChatOfTheEvidenceAndOnlyActiveChats() {
        long request = message(OTHER_GROUP, "REQ", "5591988880000@s.whatsapp.net", "Heloísa", null, "Boleto da cerca");
        long id = newCase(request);
        var preview = questions.preview(id);
        assertEquals(List.of("Obra", "Pagamentos"), preview.chats().stream().map(QuestionService.Chat::name).toList());
        assertEquals(OTHER_GROUP, preview.chatId());
        assertEquals("""
            *Conta AP-001* · Conserto da cerca
            Favorecido: José Cercas
            Destino: Santa Cruz
            Valor: *R$ 1.250,00*
            Vencimento: 10/12/2026

            Posso registrar o pagamento como autorizado? Responda a esta mensagem (segure e toque em Responder).""", preview.text());
    }

    @Test
    void replyQuotingTheQuestionIsLinkedAndWaitsForADecision() {
        long id = newCase();
        var asked = questions.ask(id, 1, GROUP, OPERATOR);
        assertEquals(GROUP, evolution.sent.get(0)[0]);
        assertEquals(1, asked.questions().size());
        assertTrue(asked.summary().pending().get(0).detail().endsWith("pergunta enviada no WhatsApp, sem resposta"));

        // Our own message comes back through the webhook, then Augusto replies quoting it; a loose message does not link.
        long own = message(GROUP, "3EB0QUESTION1", ACCOUNT, null, null, evolution.sent.get(0)[1]);
        long reply = message(GROUP, "R1", AUGUSTO, "Augusto", "3EB0QUESTION1", "Pode pagar");
        message(GROUP, "R2", AUGUSTO, "Augusto", null, "Bom dia");
        var detail = cases.get(id);
        assertEquals(List.of(own, reply), detail.messages().stream().map(MessageStore.MessageEvent::id).toList());
        assertEquals(List.of(reply), detail.questions().get(0).answers().stream().map(CaseService.Answer::messageId).toList());
        assertEquals("AWAITING_DECISION", detail.summary().status(), "a reply alone approves nothing");
        assertEquals(List.of("AWAITING_DECISION", "ANSWER_RECEIVED"), codes(detail.summary()));
        assertEquals("Nenhuma decisão registrada", detail.summary().pending().get(0).detail());
        assertEquals("Resposta de Augusto à pergunta: “Pode pagar”; registre a decisão", detail.summary().pending().get(1).detail());

        var decided = cases.decide(id, new DecisionInput(1, "APPROVED", null, null, reply, null, null), OPERATOR);
        assertEquals("AWAITING_REVIEW", decided.summary().status());
        assertFalse(decided.questions().get(0).answers().get(0).open());
        assertFalse(codes(decided.summary()).contains("ANSWER_RECEIVED"));
        assertEquals("Augusto", decided.summary().decision().authorName());
    }

    @Test
    void replyThatArrivesBeforeTheSendReturnsIsLinkedToo() {
        long id = newCase();
        evolution.duringSend = () -> message(GROUP, "FAST", AUGUSTO, "Augusto", "3EB0QUESTION1", "Ok, pode");
        var asked = questions.ask(id, 1, GROUP, OPERATOR);
        assertEquals(1, asked.messages().size());
        assertEquals(List.of("AWAITING_DECISION", "ANSWER_RECEIVED"), codes(asked.summary()));
    }

    @Test
    void unlinkedReplyStaysOutAndALaterDecisionClosesTheAnswer() throws InterruptedException {
        long id = newCase();
        questions.ask(id, 1, GROUP, OPERATOR);
        long reply = message(GROUP, "R1", AUGUSTO, "Augusto", "3EB0QUESTION1", "Pergunta pro Zé");
        cases.unlink(id, reply, OPERATOR);
        messages.linkQuestionMessages(null, null);
        assertTrue(cases.get(id).messages().isEmpty(), "someone took it out on purpose");
        assertTrue(cases.get(id).questions().get(0).answers().isEmpty());

        message(GROUP, "R2", AUGUSTO, "Augusto", "3EB0QUESTION1", "Recuso, valor alto");
        assertTrue(codes(cases.get(id).summary()).contains("ANSWER_RECEIVED"));
        Thread.sleep(5);
        // Decided by phone after the reply arrived: the reply is no longer waiting.
        var decided = cases.decide(id, new DecisionInput(1, "REFUSED", null, "Augusto", null, null, "Ligou"), OPERATOR);
        assertEquals("REFUSED", decided.summary().status());
        assertFalse(codes(decided.summary()).contains("ANSWER_RECEIVED"));
    }

    @Test
    void askIsRefusedWithoutDataChatOrConnection() {
        long incomplete = cases.create("PAYMENT", Map.of("description", "Diesel"), null, null, List.of(), OPERATOR).summary().id();
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> questions.ask(incomplete, 1, GROUP, OPERATOR)).getStatusCode());

        long id = newCase();
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
            () -> questions.ask(id, 2, GROUP, OPERATOR)).getStatusCode(), "stale version");
        assertThrows(IllegalArgumentException.class, () -> questions.ask(id, 1, "120363000000000003@g.us", OPERATOR), "inactive chat");
        assertThrows(IllegalArgumentException.class, () -> questions.ask(id, 1, "5591900000000", OPERATOR), "chat not authorized");

        evolution.state = "close";
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
            () -> questions.ask(id, 1, GROUP, OPERATOR)).getStatusCode());
        evolution.state = "open";
        evolution.nextId = null;
        assertEquals(HttpStatus.BAD_GATEWAY, assertThrows(ResponseStatusException.class,
            () -> questions.ask(id, 1, GROUP, OPERATOR)).getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM case_questions", Integer.class));
    }

    @Test
    void aQuestionForAnOlderScopeDoesNotCountAsAsked() {
        long id = newCase();
        questions.ask(id, 1, GROUP, OPERATOR);
        Map<String, String> changed = payment();
        changed.put("amount", "1300");
        var updated = cases.update(id, 1, changed, "Valor do boleto", null, OPERATOR);
        assertEquals("Nenhuma decisão registrada", updated.summary().pending().get(0).detail());
    }
}
