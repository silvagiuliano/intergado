package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.MessageStore.AttachmentIn;
import br.com.intergado.purchases.MessageStore.AttachmentKind;
import br.com.intergado.purchases.MessageStore.MessageIn;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class MediaDownloaderTest {
    static final String GROUP = "120363000000000001@g.us";
    static final byte[] PDF = "%PDF-1.4 boleto".getBytes(StandardCharsets.UTF_8);
    @TempDir Path dir;
    JdbcTemplate jdbc;
    MessageStore store;
    Path media;
    MutableClock clock = new MutableClock(Instant.parse("2026-12-02T10:00:00Z"));
    AtomicReference<Object> next = new AtomicReference<>();
    List<String> requested = new ArrayList<>();

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db"), true));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(jdbc.getDataSource());
        store = new MessageStore(jdbc);
        store.saveChat("evolution", GROUP, "Pagamentos", true, "admin@example.com");
        media = dir.resolve("media");
    }

    MediaDownloader downloader(long maxBytes) {
        return new MediaDownloader(store, pending -> {
            requested.add(pending.mediaRef());
            Object result = next.get();
            if (result instanceof Exception error) throw error;
            return (EvolutionClient.Media) result;
        }, media, maxBytes, clock, true);
    }

    long attachment(String connector, String sha256, Long size) {
        store.saveChat(connector, GROUP, "Pagamentos", true, "admin@example.com");
        var result = store.ingest(new MessageIn(connector, "5591999990000", GROUP, "M" + System.nanoTime(), null, null,
            "5591988880000@s.whatsapp.net", null, null, false, null, Instant.parse("2026-12-02T09:00:00Z"), null, "boleto",
            List.of(new AttachmentIn(AttachmentKind.DOCUMENT, "application/pdf", "boleto.pdf", size, "ref-1", sha256)), "{}"));
        return jdbc.queryForObject("SELECT id FROM attachments WHERE message_event_id = ?", Long.class, result.id());
    }

    String column(long id, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM attachments WHERE id = ?", String.class, id);
    }

    @Test
    void downloadedFileIsStoredWithItsHash() throws Exception {
        long id = attachment("evolution", MediaDownloader.sha256(PDF), null);
        next.set(new EvolutionClient.Media(PDF, "application/pdf", "boleto.pdf"));
        assertEquals(1, downloader(1000).run());
        assertEquals(List.of("ref-1"), requested);
        assertEquals("AVAILABLE", column(id, "status"));
        assertEquals("2026/12/" + id + ".pdf", column(id, "storage_path"));
        assertEquals(MediaDownloader.sha256(PDF), column(id, "sha256"));
        assertEquals(String.valueOf(PDF.length), column(id, "size_bytes"));
        assertArrayEquals(PDF, Files.readAllBytes(media.resolve(column(id, "storage_path"))));
        assertEquals(0, downloader(1000).run(), "nothing left to download");
        assertTrue(store.mediaFile(id).isPresent());
        try (var files = Files.walk(media)) {
            assertEquals(1, files.filter(Files::isRegularFile).count(), "no temporary file left behind");
        }
    }

    @Test
    void failuresAreRetriedLaterAndThenKeptAsFailed() {
        long id = attachment("evolution", null, null);
        next.set(new IllegalStateException("Evolution API não respondeu"));
        var downloader = downloader(1000);
        for (int attempt = 1; attempt <= MediaDownloader.BACKOFF.size(); attempt++) {
            assertEquals(1, downloader.run());
            assertEquals("PENDING", column(id, "status"));
            assertEquals(0, downloader.run(), "not due before the backoff");
            clock.advance(MediaDownloader.BACKOFF.get(attempt - 1));
        }
        assertEquals(1, downloader.run());
        assertEquals("FAILED", column(id, "status"));
        assertEquals("Conector: Evolution API não respondeu", column(id, "error"));
        assertEquals("5", column(id, "attempts"));
        clock.advance(Duration.ofDays(1));
        assertEquals(0, downloader.run(), "FAILED waits for an operator");

        assertTrue(store.retryMedia(id));
        assertFalse(store.retryMedia(id), "only FAILED goes back to the queue");
        next.set(new EvolutionClient.Media(PDF, null, null));
        assertEquals(1, downloader.run());
        assertEquals("AVAILABLE", column(id, "status"));
        assertNull(column(id, "error"));
    }

    @Test
    void hashDifferentFromTheMessageIsAPermanentFailure() {
        long id = attachment("evolution", "0".repeat(64), null);
        next.set(new EvolutionClient.Media(PDF, "application/pdf", null));
        downloader(1000).run();
        assertEquals("FAILED", column(id, "status"));
        assertTrue(column(id, "error").startsWith("sha256 do arquivo baixado"));
        assertNull(column(id, "storage_path"));
    }

    @Test
    void filesAboveTheLimitAreNotDownloaded() {
        long declared = attachment("evolution", null, 5000L);
        downloader(1000).run();
        assertEquals("FAILED", column(declared, "status"));
        assertTrue(requested.isEmpty(), "declared size above the limit: no download");

        long undeclared = attachment("evolution", null, null);
        next.set(new EvolutionClient.Media(PDF, null, null));
        downloader(PDF.length - 1).run();
        assertEquals("FAILED", column(undeclared, "status"));
    }

    @Test
    void otherConnectorsAreLeftAlone() {
        long id = attachment("wacli", null, null);
        assertEquals(0, downloader(1000).run());
        assertEquals("PENDING", column(id, "status"));
    }

    @Test
    void storedPathCannotEscapeTheMediaVolume() {
        assertThrows(IllegalArgumentException.class, () -> downloader(1000).resolve("../test.db"));
    }

    static class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
