package br.com.intergado.purchases;

import br.com.intergado.purchases.ChatExportParser.DateOrder;
import br.com.intergado.purchases.ChatExportParser.ParsedAttachment;
import br.com.intergado.purchases.ChatExportParser.ParsedMessage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Imports a WhatsApp chat export (.zip with the .txt and the files, or the .txt alone) through the same
 * MessageStore.ingest used by the connectors: same scope rule, same idempotency. The external id is derived from
 * the message content, so importing the same export again, or a later export of the same chat, adds only what is new.
 */
@Service
public class ChatExportImporter {
    private static final Logger log = LoggerFactory.getLogger(ChatExportImporter.class);
    static final String CONNECTOR = "whatsapp_export";
    static final String ACCOUNT = "exportacao";
    private static final long MAX_TEXT_BYTES = 20L * 1024 * 1024;
    private static final int MAX_ENTRIES = 20_000;
    private static final int MAX_MESSAGE_CHARS = 65_535;
    private static final Map<String, String> MIME = Map.ofEntries(
        Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"), Map.entry("png", "image/png"),
        Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("heic", "image/heic"),
        Map.entry("opus", "audio/ogg"), Map.entry("ogg", "audio/ogg"), Map.entry("m4a", "audio/mp4"),
        Map.entry("mp3", "audio/mpeg"), Map.entry("aac", "audio/aac"), Map.entry("mp4", "video/mp4"),
        Map.entry("3gp", "video/3gpp"), Map.entry("mov", "video/quicktime"), Map.entry("pdf", "application/pdf"),
        Map.entry("txt", "text/plain"), Map.entry("csv", "text/csv"), Map.entry("vcf", "text/vcard"),
        Map.entry("doc", "application/msword"), Map.entry("xls", "application/vnd.ms-excel"),
        Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));

    /** stored, duplicates and filesSaved are null in a dry run (nothing is written). */
    public record Summary(boolean dryRun, String chatId, String textFile, String dateOrder, String zone, int messages,
                          int senders, String firstAt, String lastAt, int systemLines, int skippedLines,
                          List<String> skippedSamples, int attachments, int filesInExport, int filesMissing,
                          int filesOmitted, Integer stored, Integer duplicates, Integer filesSaved) {}

    private final MessageStore store;
    private final MediaDownloader media;
    private final JsonMapper json;

    public ChatExportImporter(MessageStore store, MediaDownloader media, JsonMapper json) {
        this.store = store;
        this.media = media;
        this.json = json;
    }

    /**
     * upload is a .zip or a .txt on disk. The chat (connector whatsapp_export, id = chatName) is authorized by the
     * import itself, since an admin chose to bring it in; a chat deactivated before stays closed.
     */
    public Summary importExport(Path upload, String uploadName, String chatName, DateOrder order, ZoneId zone,
                                boolean dryRun, String by) throws IOException {
        String chatId = chatName == null ? "" : chatName.strip();
        if (chatId.isEmpty() || chatId.length() > 120) throw new IllegalArgumentException("Informe o nome da conversa (até 120 caracteres).");
        try (Export export = open(upload, uploadName)) {
            var parsed = ChatExportParser.parse(export.text(), order);
            if (parsed.messages().isEmpty()) {
                throw new IllegalArgumentException("Nenhuma mensagem reconhecida no arquivo. Confira se é a exportação de conversa do WhatsApp.");
            }
            int attachments = 0, inExport = 0, missing = 0, omitted = 0;
            for (ParsedMessage m : parsed.messages()) {
                for (ParsedAttachment a : m.attachments()) {
                    attachments++;
                    if (a.omitted()) omitted++;
                    else if (export.files().containsKey(a.fileName())) inExport++;
                    else missing++;
                }
            }
            Integer stored = null, duplicates = null, saved = null;
            if (!dryRun) {
                Optional<Boolean> active = store.chatActive(CONNECTOR, chatId);
                if (active.isPresent() && !active.get()) {
                    throw new IllegalStateException("A conversa \"" + chatId + "\" foi desativada para captura; reative-a antes de importar.");
                }
                if (active.isEmpty()) store.saveChat(CONNECTOR, chatId, chatId, true, by);
                int[] counts = ingest(parsed.messages(), export, chatId, zone);
                stored = counts[0];
                duplicates = counts[1];
                saved = counts[2];
                log.info("Exportação {} importada em \"{}\" por {}: {} novas, {} repetidas, {} arquivos gravados",
                    uploadName, chatId, by, stored, duplicates, saved);
            }
            var messages = parsed.messages();
            long senders = messages.stream().map(ParsedMessage::sender).distinct().count();
            return new Summary(dryRun, chatId, export.textName(), parsed.order().name(), zone.getId(), messages.size(),
                (int) senders, instant(messages.get(0), zone), instant(messages.get(messages.size() - 1), zone),
                parsed.systemLines(), parsed.skippedLines(), parsed.skippedSamples(), attachments, inExport, missing, omitted,
                stored, duplicates, saved);
        }
    }

    private int[] ingest(List<ParsedMessage> messages, Export export, String chatId, ZoneId zone) throws IOException {
        int stored = 0, duplicates = 0, saved = 0;
        Map<String, Integer> occurrences = new HashMap<>();
        Instant now = Instant.now();
        for (ParsedMessage m : messages) {
            String base = String.join("\n", chatId, m.at().toString(), m.sender(), m.text() == null ? "" : m.text(),
                String.join("|", m.attachments().stream().map(a -> a.omitted() ? "<omitida:" + a.kind() + ">" : a.fileName()).toList()));
            // Same minute, same person, same text: kept apart by their order in the file.
            int occurrence = occurrences.merge(base, 1, Integer::sum);
            String externalId = "exp-" + AuthController.sha256(base + "\n" + occurrence).substring(0, 40);
            List<MessageStore.AttachmentIn> attachmentsIn = new ArrayList<>();
            for (ParsedAttachment a : m.attachments()) {
                ZipEntry entry = a.omitted() ? null : export.files().get(a.fileName());
                attachmentsIn.add(new MessageStore.AttachmentIn(a.kind(), a.omitted() ? null : mime(a.fileName()), a.fileName(),
                    entry == null || entry.getSize() < 0 ? null : entry.getSize(), null, null));
            }
            String text = m.text() != null && m.text().length() > MAX_MESSAGE_CHARS ? m.text().substring(0, MAX_MESSAGE_CHARS) : m.text();
            Map<String, Object> raw = new LinkedHashMap<>();
            raw.put("source", CONNECTOR);
            raw.put("file", export.textName());
            raw.put("line", m.line());
            raw.put("localTime", m.at().toString());
            raw.put("zone", zone.getId());
            var result = store.ingest(new MessageStore.MessageIn(CONNECTOR, ACCOUNT, chatId, externalId, null, MessageStore.EventType.NEW,
                m.sender(), m.sender(), null, false, null, m.at().atZone(zone).toInstant(), now, text, attachmentsIn,
                json.writeValueAsString(raw)));
            if (result.outcome() == MessageStore.Outcome.STORED) stored++;
            else if (result.outcome() == MessageStore.Outcome.DUPLICATE) duplicates++;
            else continue;
            // New message or a repeated one whose file did not come last time: store what this export brings.
            for (var row : store.attachmentsOf(result.id())) {
                if (row.status().equals("AVAILABLE") || row.position() >= m.attachments().size()) continue;
                ParsedAttachment a = m.attachments().get(row.position());
                if (a.omitted()) {
                    if (row.status().equals("PENDING")) store.mediaFailed(row.id(), "Veio como mídia oculta na exportação, sem o arquivo", null);
                    continue;
                }
                ZipEntry entry = export.files().get(a.fileName());
                if (entry == null) {
                    if (row.status().equals("PENDING")) {
                        store.mediaFailed(row.id(), "O arquivo não veio na exportação; importe de novo com ele", null);
                    }
                    continue;
                }
                if (save(row.id(), a, entry, export)) saved++;
            }
        }
        return new int[] {stored, duplicates, saved};
    }

    private boolean save(long attachmentId, ParsedAttachment a, ZipEntry entry, Export export) throws IOException {
        long max = media.maxBytes();
        byte[] bytes;
        try (InputStream in = export.zip().getInputStream(entry)) {
            bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, max + 1));
        }
        if (bytes.length > max) {
            store.mediaFailed(attachmentId, "Arquivo acima do limite de " + max + " bytes (MEDIA_MAX_BYTES)", null);
            return false;
        }
        String ext = ChatExportParser.extension(a.fileName());
        String relative = media.write(attachmentId, bytes, ext.matches("[a-z0-9]{1,5}") ? "." + ext : "");
        store.mediaStored(attachmentId, relative, MediaDownloader.sha256(bytes), bytes.length, mime(a.fileName()));
        return true;
    }

    private static String mime(String fileName) {
        return MIME.get(ChatExportParser.extension(fileName));
    }

    private static String instant(ParsedMessage m, ZoneId zone) {
        return MessageStore.TIMESTAMP.format(m.at().atZone(zone).toInstant());
    }

    /** files: the other entries of the zip by file name (folders ignored), as the .txt refers to them. */
    private record Export(String textName, String text, ZipFile zip, Map<String, ZipEntry> files) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            if (zip != null) zip.close();
        }
    }

    private static Export open(Path upload, String uploadName) throws IOException {
        String name = uploadName == null ? "conversa.txt" : Path.of(uploadName).getFileName().toString();
        if (!isZip(upload)) {
            if (Files.size(upload) > MAX_TEXT_BYTES) throw new IllegalArgumentException("Texto da conversa acima de 20 MB.");
            return new Export(name, decode(Files.readAllBytes(upload)), null, Map.of());
        }
        ZipFile zip;
        try {
            zip = new ZipFile(upload.toFile(), StandardCharsets.UTF_8);
        } catch (ZipException error) {
            throw new IllegalArgumentException("Arquivo .zip inválido: " + error.getMessage());
        }
        try {
            Map<String, ZipEntry> files = new HashMap<>();
            List<ZipEntry> texts = new ArrayList<>();
            int count = 0;
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (++count > MAX_ENTRIES) throw new IllegalArgumentException("O .zip tem mais de " + MAX_ENTRIES + " arquivos.");
                if (entry.isDirectory()) continue;
                String base = baseName(entry.getName());
                if (base.startsWith(".") || entry.getName().startsWith("__MACOSX/")) continue;
                files.putIfAbsent(base, entry);
                if (base.toLowerCase(Locale.ROOT).endsWith(".txt")) texts.add(entry);
            }
            ZipEntry chat = chooseText(texts);
            if (chat.getSize() > MAX_TEXT_BYTES) throw new IllegalArgumentException("Texto da conversa acima de 20 MB.");
            byte[] bytes;
            try (InputStream in = zip.getInputStream(chat)) {
                bytes = in.readNBytes((int) MAX_TEXT_BYTES + 1);
            }
            if (bytes.length > MAX_TEXT_BYTES) throw new IllegalArgumentException("Texto da conversa acima de 20 MB.");
            files.remove(baseName(chat.getName()));
            return new Export(baseName(chat.getName()), decode(bytes), zip, files);
        } catch (IOException | RuntimeException error) {
            zip.close();
            throw error;
        }
    }

    /** _chat.txt (iPhone), else the one named after WhatsApp (Android), else the only .txt in the zip. */
    private static ZipEntry chooseText(List<ZipEntry> texts) {
        if (texts.isEmpty()) throw new IllegalArgumentException("O .zip não tem o .txt da conversa.");
        for (ZipEntry e : texts) if (baseName(e.getName()).equals("_chat.txt")) return e;
        List<ZipEntry> named = texts.stream().filter(e -> baseName(e.getName()).toLowerCase(Locale.ROOT).contains("whatsapp")).toList();
        if (named.size() == 1) return named.get(0);
        if (texts.size() == 1) return texts.get(0);
        throw new IllegalArgumentException("O .zip tem mais de um .txt e não dá para saber qual é a conversa.");
    }

    private static String baseName(String entryName) {
        String name = entryName.replace('\\', '/');
        return name.substring(name.lastIndexOf('/') + 1);
    }

    private static boolean isZip(Path upload) throws IOException {
        try (InputStream in = Files.newInputStream(upload)) {
            byte[] head = in.readNBytes(4);
            return head.length == 4 && head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4;
        }
    }

    private static String decode(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException error) {
            throw new IllegalArgumentException("O texto da conversa não está em UTF-8, como o WhatsApp exporta.");
        }
    }
}
