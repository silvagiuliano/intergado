package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.MessageStore.AttachmentIn;
import br.com.intergado.purchases.MessageStore.AttachmentKind;
import br.com.intergado.purchases.MessageStore.EventType;
import br.com.intergado.purchases.MessageStore.MessageIn;
import br.com.intergado.purchases.MessageStore.Outcome;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class MessageStoreTest {
    static final String GROUP = "120363000000000001@g.us";
    @TempDir Path dir;
    JdbcTemplate jdbc;
    MessageStore store;

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db"), true));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(jdbc.getDataSource());
        store = new MessageStore(jdbc);
        store.saveChat("evolution", GROUP, "Pagamentos", true, "admin@example.com");
    }

    private MessageIn message(String chat, String externalId, String eventId, EventType type, String text,
                              List<AttachmentIn> attachments) {
        return new MessageIn("evolution", "5591999990000", chat, externalId, eventId, type, "5591988880000@s.whatsapp.net",
            "Heloísa", null, false, null, Instant.parse("2026-11-05T12:00:00Z"), null, text, attachments, "{\"k\":1}");
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    @Test
    void redeliveryReturnsTheSameRecord() {
        var attachment = new AttachmentIn(AttachmentKind.DOCUMENT, "application/pdf", "boleto.pdf", 1200L, "media-1", null);
        var first = store.ingest(message(GROUP, "ABC", null, EventType.NEW, "Boleto da obra", List.of(attachment)));
        var again = store.ingest(message(GROUP, "ABC", null, EventType.NEW, "Boleto da obra", List.of(attachment)));
        assertEquals(Outcome.STORED, first.outcome());
        assertEquals(Outcome.DUPLICATE, again.outcome());
        assertEquals(first.id(), again.id());
        assertEquals(1, count("message_events"));
        assertEquals(1, count("attachments"));
    }

    @Test
    void editsAndDeletionAddHistoryInsteadOfBeingDropped() {
        store.ingest(message(GROUP, "ABC", null, EventType.NEW, "R$ 1.200", List.of()));
        var edit = store.ingest(message(GROUP, "ABC", null, EventType.EDIT, "R$ 1.250", List.of()));
        var editAgain = store.ingest(message(GROUP, "ABC", null, EventType.EDIT, "R$ 1.250", List.of()));
        var secondEdit = store.ingest(message(GROUP, "ABC", null, EventType.EDIT, "R$ 1.300", List.of()));
        var delete = store.ingest(message(GROUP, "ABC", null, EventType.DELETE, null, List.of()));
        assertEquals(Outcome.STORED, edit.outcome());
        assertEquals(Outcome.DUPLICATE, editAgain.outcome());
        assertEquals(Outcome.STORED, secondEdit.outcome());
        assertEquals(Outcome.STORED, delete.outcome());
        assertEquals(4, count("message_events"));
    }

    @Test
    void connectorEventIdDecidesWhatIsARedelivery() {
        // Same file sent twice is two real messages; the connector tells them apart by event id.
        var a = store.ingest(message(GROUP, "ABC", "evt-1", EventType.EDIT, "igual", List.of()));
        var b = store.ingest(message(GROUP, "ABC", "evt-2", EventType.EDIT, "igual", List.of()));
        var c = store.ingest(message(GROUP, "ABC", "evt-1", EventType.EDIT, "igual", List.of()));
        assertEquals(Outcome.STORED, b.outcome());
        assertEquals(a.id(), c.id());
        assertEquals(2, count("message_events"));
    }

    @Test
    void chatOutsideTheScopeIsNotStored() {
        var result = store.ingest(message("5591977770000@s.whatsapp.net", "XYZ", null, EventType.NEW, "conversa pessoal", List.of()));
        assertEquals(Outcome.IGNORED_CHAT, result.outcome());
        assertNull(result.id());

        store.saveChat("evolution", GROUP, "Pagamentos", false, "admin@example.com");
        assertEquals(Outcome.IGNORED_CHAT, store.ingest(message(GROUP, "DEF", null, EventType.NEW, "depois", List.of())).outcome());
        assertEquals(0, count("message_events"));
    }

    @Test
    void listingKeepsOriginAndAttachmentsPending() {
        store.ingest(new MessageIn("evolution", "5591999990000", GROUP, "ABC", null, null, "5591966660000@s.whatsapp.net",
            "Augusto", "5591955550000@s.whatsapp.net", true, "Q1", Instant.parse("2026-11-05T12:00:00.5Z"),
            Instant.parse("2026-11-05T12:00:03Z"), "Encaminhado", List.of(new AttachmentIn(null, null, null, null, "m", null)), null));
        var listed = store.list(GROUP, 10);
        assertEquals(1, listed.size());
        var event = listed.get(0);
        assertEquals("NEW", event.eventType());
        assertTrue(event.forwarded());
        assertEquals("5591955550000@s.whatsapp.net", event.originalAuthor());
        assertEquals("2026-11-05T12:00:00.500Z", event.messageAt());
        assertEquals("2026-11-05T12:00:03.000Z", event.capturedAt());
        assertEquals("OTHER", event.attachments().get(0).kind());
        assertEquals("PENDING", event.attachments().get(0).status());
        assertNull(event.attachments().get(0).sizeBytes());
    }
}
