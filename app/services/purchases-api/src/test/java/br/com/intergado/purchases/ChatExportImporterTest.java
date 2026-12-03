package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.ChatExportParser.DateOrder;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.json.JsonMapper;

class ChatExportImporterTest {
    static final ZoneId CUIABA = ZoneId.of("America/Cuiaba");
    static final String CHAT = "Pagamentos Fazenda";
    static final byte[] PDF = "%PDF-1.4 boleto da ração".getBytes(StandardCharsets.UTF_8);
    static final String TEXT = """
        02/12/2026 08:10 - Ana criou o grupo "Pagamentos"
        02/12/2026 08:15 - Ana: Boleto da ração, R$ 12.500,00
        02/12/2026 08:16 - Ana: BOLETO-123.pdf (arquivo anexado)
        02/12/2026 08:20 - Bruno: <Mídia oculta>
        02/12/2026 08:21 - Bruno: ok
        02/12/2026 08:21 - Bruno: ok
        """;

    @TempDir Path dir;
    JdbcTemplate jdbc;
    MessageStore store;
    MediaDownloader media;
    ChatExportImporter importer;

    @BeforeEach
    void database() {
        jdbc = new JdbcTemplate(new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db"), true));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(jdbc.getDataSource());
        store = new MessageStore(jdbc);
        media = new MediaDownloader(store, pending -> { throw new AssertionError("export files are never downloaded"); },
            dir.resolve("media"), 1024, Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC), true);
        importer = new ChatExportImporter(store, media, JsonMapper.builder().build());
    }

    Path zip(String name, String text, Map<String, byte[]> files) throws IOException {
        Path path = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(path); ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("Conversa do WhatsApp com Pagamentos.txt"));
            zip.write(text.getBytes(StandardCharsets.UTF_8));
            for (var file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(file.getKey()));
                zip.write(file.getValue());
            }
        }
        return path;
    }

    ChatExportImporter.Summary run(Path upload, boolean dryRun) throws IOException {
        return importer.importExport(upload, upload.getFileName().toString(), CHAT, DateOrder.AUTO, CUIABA, dryRun, "admin@example.com");
    }

    int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    String attachment(String column, String fileNameOrKind) {
        return jdbc.queryForObject("SELECT " + column + " FROM attachments WHERE coalesce(file_name, kind) = ?", String.class, fileNameOrKind);
    }

    @Test
    void dryRunOnlySummarizes() throws IOException {
        var summary = run(zip("export.zip", TEXT, Map.of("BOLETO-123.pdf", PDF)), true);

        assertTrue(summary.dryRun());
        assertEquals(5, summary.messages());
        assertEquals(2, summary.senders());
        assertEquals(1, summary.systemLines());
        assertEquals(2, summary.attachments());
        assertEquals(1, summary.filesInExport());
        assertEquals(1, summary.filesOmitted());
        assertEquals(0, summary.filesMissing());
        assertEquals("DMY", summary.dateOrder());
        assertEquals("2026-12-02T12:15:00.000Z", summary.firstAt());
        assertNull(summary.stored());
        assertEquals(0, count("message_events"));
        assertEquals(0, count("authorized_chats"));
    }

    @Test
    void importsThroughTheIngestPathWithFiles() throws IOException {
        var summary = run(zip("export.zip", TEXT, Map.of("pasta/BOLETO-123.pdf", PDF)), false);

        assertEquals(5, summary.stored());
        assertEquals(0, summary.duplicates());
        assertEquals(1, summary.filesSaved());
        assertTrue(store.authorized(ChatExportImporter.CONNECTOR, CHAT));

        var messages = store.list(CHAT, true, 50);
        assertEquals(5, messages.size());
        var first = messages.get(messages.size() - 1);
        assertEquals("Ana", first.sender());
        assertEquals("2026-12-02T12:15:00.000Z", first.messageAt());
        assertEquals(CHAT, first.chatName());

        assertEquals("AVAILABLE", attachment("status", "BOLETO-123.pdf"));
        assertEquals(MediaDownloader.sha256(PDF), attachment("sha256", "BOLETO-123.pdf"));
        assertEquals("application/pdf", attachment("mime_type", "BOLETO-123.pdf"));
        Path stored = media.resolve(attachment("storage_path", "BOLETO-123.pdf"));
        assertArrayEquals(PDF, Files.readAllBytes(stored));
        assertTrue(stored.toString().endsWith(".pdf"));

        assertEquals("FAILED", attachment("status", "OTHER"));
        assertEquals("Veio como mídia oculta na exportação, sem o arquivo", attachment("error", "OTHER"));
        // No connector can fetch an exported file: the retry route refuses it.
        long omittedId = jdbc.queryForObject("SELECT id FROM attachments WHERE file_name IS NULL", Long.class);
        assertFalse(store.retryMedia(omittedId));
    }

    @Test
    void importingAgainAddsOnlyWhatIsNewAndFillsMissingFiles() throws IOException {
        var withoutFile = run(zip("sem-arquivo.zip", TEXT, Map.of()), false);
        assertEquals(1, withoutFile.filesMissing());
        assertEquals("FAILED", attachment("status", "BOLETO-123.pdf"));

        String later = TEXT + "03/12/2026 09:00 - Ana: Pago, segue comprovante\n";
        var again = run(zip("completo.zip", later, Map.of("BOLETO-123.pdf", PDF)), false);

        assertEquals(1, again.stored());
        assertEquals(5, again.duplicates());
        assertEquals(1, again.filesSaved());
        assertEquals(6, count("message_events"));
        assertEquals(2, count("attachments"));
        assertEquals("AVAILABLE", attachment("status", "BOLETO-123.pdf"));
        // The two identical "ok" at 08:21 stay two messages, also after the second import.
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM message_events WHERE text = 'ok'", Integer.class));
    }

    @Test
    void plainTextExportLeavesFilesAsMissing() throws IOException {
        Path txt = dir.resolve("Conversa.txt");
        Files.writeString(txt, TEXT);
        var summary = run(txt, false);
        assertEquals(5, summary.stored());
        assertEquals(1, summary.filesMissing());
        assertEquals("O arquivo não veio na exportação; importe de novo com ele", attachment("error", "BOLETO-123.pdf"));
    }

    @Test
    void fileAboveTheLimitIsNotStored() throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("BOLETO-123.pdf", new byte[2048]);
        var summary = run(zip("grande.zip", TEXT, files), false);
        assertEquals(0, summary.filesSaved());
        assertEquals("FAILED", attachment("status", "BOLETO-123.pdf"));
        assertTrue(attachment("error", "BOLETO-123.pdf").contains("MEDIA_MAX_BYTES"));
    }

    @Test
    void deactivatedChatIsNotReopenedByAnImport() throws IOException {
        store.saveChat(ChatExportImporter.CONNECTOR, CHAT, CHAT, false, "admin@example.com");
        Path upload = zip("export.zip", TEXT, Map.of());
        assertThrows(IllegalStateException.class, () -> run(upload, false));
        assertEquals(0, count("message_events"));
    }

    @Test
    void refusesFilesThatAreNotAnExport() throws IOException {
        Path other = dir.resolve("planilha.txt");
        Files.writeString(other, "coluna1;coluna2\n1;2\n");
        assertThrows(IllegalArgumentException.class, () -> run(other, true));
        Path latin1 = dir.resolve("latin1.txt");
        Files.write(latin1, "02/12/2026 08:15 - Ana: ração".getBytes(StandardCharsets.ISO_8859_1));
        assertThrows(IllegalArgumentException.class, () -> run(latin1, true));
    }
}
