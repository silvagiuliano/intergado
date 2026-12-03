package br.com.intergado.purchases;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores message events from the connectors before any interpretation.
 * Only chats in authorized_chats are stored; a technical redelivery returns the existing record.
 */
@Service
public class MessageStore {
    /** Same text format as strftime('%Y-%m-%dT%H:%M:%fZ'), so dates sort as strings. */
    static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    public enum EventType { NEW, EDIT, DELETE }
    public enum AttachmentKind { IMAGE, AUDIO, VIDEO, DOCUMENT, STICKER, OTHER }
    public enum Outcome { STORED, DUPLICATE, IGNORED_CHAT }

    public record AttachmentIn(AttachmentKind kind, String mimeType, String fileName, Long sizeBytes,
                               String mediaRef, String sha256) {}

    /** eventId is optional: when the connector has a per-event id, it decides what counts as a redelivery. */
    public record MessageIn(String connector, String account, String chatId, String externalId, String eventId,
                            EventType eventType, String sender, String senderName, String originalAuthor,
                            boolean forwarded, String quotedExternalId, Instant messageAt, Instant capturedAt,
                            String text, List<AttachmentIn> attachments, String rawJson) {}

    public record Result(Long id, Outcome outcome) {}

    /** sameFileCases: cases whose evidence has a file with the same sha256 (possible duplicate), from any message. */
    public record Attachment(long id, int position, String kind, String mimeType, String fileName, Long sizeBytes,
                             String sha256, String status, String error, int attempts, String transcription,
                             List<CaseRef> sameFileCases) {}

    public record CaseRef(long id, String code) {}

    /** caseIds: cases this message (any event with the same external id) is linked to. */
    public record MessageEvent(long id, String connector, String account, String chatId, String chatName, String externalId,
                               String eventType, String sender, String senderName, String originalAuthor,
                               boolean forwarded, String quotedExternalId, String messageAt, String capturedAt,
                               String receivedAt, String text, List<Attachment> attachments, List<Long> caseIds) {}

    /** An attachment waiting for download, with what the connector needs to fetch it again. */
    public record PendingMedia(long id, String connector, String mediaRef, String declaredSha256, Long declaredSize,
                               String mimeType, String rawJson, int attempts) {}

    public record MediaFile(long id, String storagePath, String mimeType, String fileName) {}

    public record Chat(String connector, String chatId, String name, boolean active, String updatedAt, String updatedBy) {}

    private final JdbcTemplate jdbc;

    public MessageStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Result ingest(MessageIn in) {
        if (!authorized(in.connector(), in.chatId())) return new Result(null, Outcome.IGNORED_CHAT);
        EventType type = in.eventType() == null ? EventType.NEW : in.eventType();
        String key = dedupeKey(in.eventId(), type, in.text());
        Instant captured = in.capturedAt() == null ? Instant.now() : in.capturedAt();
        List<Long> inserted = jdbc.queryForList("""
            INSERT INTO message_events (connector, account, chat_id, external_id, event_type, dedupe_key, sender,
              sender_name, original_author, forwarded, quoted_external_id, message_at, captured_at, text, raw_json)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (connector, account, chat_id, external_id, dedupe_key) DO NOTHING
            RETURNING id
            """, Long.class, in.connector(), in.account(), in.chatId(), in.externalId(), type.name(), key,
            in.sender(), blank(in.senderName()), blank(in.originalAuthor()), in.forwarded() ? 1 : 0,
            blank(in.quotedExternalId()), TIMESTAMP.format(in.messageAt()), TIMESTAMP.format(captured),
            in.text(), in.rawJson());
        if (inserted.isEmpty()) {
            Long existing = jdbc.queryForObject("""
                SELECT id FROM message_events
                WHERE connector = ? AND account = ? AND chat_id = ? AND external_id = ? AND dedupe_key = ?
                """, Long.class, in.connector(), in.account(), in.chatId(), in.externalId(), key);
            return new Result(existing, Outcome.DUPLICATE);
        }
        long id = inserted.get(0);
        List<AttachmentIn> attachments = in.attachments() == null ? List.of() : in.attachments();
        for (int position = 0; position < attachments.size(); position++) {
            AttachmentIn a = attachments.get(position);
            jdbc.update("""
                INSERT INTO attachments (message_event_id, position, kind, mime_type, file_name, size_bytes, media_ref, sha256)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, position, (a.kind() == null ? AttachmentKind.OTHER : a.kind()).name(), blank(a.mimeType()),
                blank(a.fileName()), a.sizeBytes(), blank(a.mediaRef()), blank(a.sha256()));
        }
        linkQuestionMessages(id, null);
        return new Result(id, Outcome.STORED);
    }

    /**
     * Links to its case the question the app sent (it comes back through the webhook) and every reply that quotes it.
     * Limited to one event or one question. A message someone already linked or unlinked on that case is left alone.
     */
    public void linkQuestionMessages(Long eventId, Long questionId) {
        jdbc.update("""
            INSERT INTO case_messages (case_id, message_event_id, linked_by)
            SELECT DISTINCT q.case_id, e.id, 'whatsapp' FROM case_questions q
            JOIN message_events e ON e.connector = q.connector AND e.chat_id = q.chat_id
              AND (e.external_id = q.external_id OR e.quoted_external_id = q.external_id)
            WHERE e.event_type = 'NEW' AND (? IS NULL OR e.id = ?) AND (? IS NULL OR q.id = ?)
              AND NOT EXISTS (SELECT 1 FROM case_messages cm JOIN message_events l ON l.id = cm.message_event_id
                              WHERE cm.case_id = q.case_id AND %s)
            ON CONFLICT (case_id, message_event_id) DO NOTHING
            """.formatted(SAME_MESSAGE), eventId, eventId, questionId, questionId);
    }

    /**
     * A new message and its deletion happen once per external id. Edits are kept one per distinct text,
     * so a redelivered edit is recognized and a second, different edit is stored.
     */
    static String dedupeKey(String eventId, EventType type, String text) {
        if (eventId != null && !eventId.isBlank()) return "id:" + eventId.trim();
        if (type == EventType.EDIT) return "EDIT:" + AuthController.sha256(text == null ? "" : text);
        return type.name();
    }

    public boolean authorized(String connector, String chatId) {
        Integer found = jdbc.queryForObject("SELECT count(*) FROM authorized_chats WHERE connector = ? AND chat_id = ? AND active = 1",
            Integer.class, connector, chatId);
        return found != null && found > 0;
    }

    /** Same message: events sharing connector, account, chat and external id (the NEW one and its edits/deletion). */
    private static final String SAME_MESSAGE = """
        l.connector = e.connector AND l.account = e.account AND l.chat_id = e.chat_id AND l.external_id = e.external_id""";
    private static final String LINKED = """
        EXISTS (SELECT 1 FROM case_messages cm JOIN message_events l ON l.id = cm.message_event_id
                WHERE cm.unlinked_at IS NULL AND %s%s)""";

    public List<MessageEvent> list(String chatId, int limit) {
        return list(chatId, false, limit);
    }

    /** Newest first. unlinked: only messages that no case uses as evidence yet (the inbox). */
    public List<MessageEvent> list(String chatId, boolean unlinked, int limit) {
        List<String> where = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (chatId != null && !chatId.isBlank()) {
            where.add("e.chat_id = ?");
            params.add(chatId);
        }
        if (unlinked) where.add("NOT " + LINKED.formatted(SAME_MESSAGE, ""));
        params.add(limit);
        return query((where.isEmpty() ? "" : "WHERE " + String.join(" AND ", where)) + " ORDER BY e.message_at DESC, e.id DESC LIMIT ?",
            params.toArray());
    }

    /** Every event of the messages linked to the case, oldest first, so edits and deletions follow the original. */
    public List<MessageEvent> forCase(long caseId) {
        return query("WHERE " + LINKED.formatted(SAME_MESSAGE, " AND cm.case_id = ?") + " ORDER BY e.message_at, e.id", caseId);
    }

    public boolean exists(long id) {
        return !jdbc.queryForList("SELECT id FROM message_events WHERE id = ?", Long.class, id).isEmpty();
    }

    private List<MessageEvent> query(String clauses, Object... params) {
        List<MessageEvent> events = jdbc.query("""
            SELECT e.*, c.name AS chat_name FROM message_events e
            LEFT JOIN authorized_chats c ON c.connector = e.connector AND c.chat_id = e.chat_id
            """ + clauses, this::mapEvent, params);
        if (events.isEmpty()) return events;
        String ids = events.stream().map(e -> String.valueOf(e.id())).collect(Collectors.joining(","));
        Map<Long, List<Attachment>> byEvent = jdbc.query(
            "SELECT * FROM attachments WHERE message_event_id IN (" + ids + ") ORDER BY message_event_id, position",
            (rs, row) -> Map.entry(rs.getLong("message_event_id"), mapAttachment(rs)))
            .stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        Map<Long, List<CaseRef>> sameFile = sameFileCases(byEvent.values().stream().flatMap(List::stream)
            .filter(a -> a.sha256() != null).map(a -> String.valueOf(a.id())).collect(Collectors.joining(",")));
        byEvent.replaceAll((event, list) -> list.stream().map(a -> new Attachment(a.id(), a.position(), a.kind(), a.mimeType(),
            a.fileName(), a.sizeBytes(), a.sha256(), a.status(), a.error(), a.attempts(), a.transcription(),
            sameFile.getOrDefault(a.id(), List.of()))).toList());
        Map<Long, List<Long>> cases = jdbc.query("""
            SELECT DISTINCT e.id, cm.case_id FROM message_events e
            JOIN message_events l ON %s
            JOIN case_messages cm ON cm.message_event_id = l.id AND cm.unlinked_at IS NULL
            WHERE e.id IN (%s) ORDER BY cm.case_id
            """.formatted(SAME_MESSAGE, ids), (rs, row) -> Map.entry(rs.getLong(1), rs.getLong(2)))
            .stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        return events.stream().map(e -> new MessageEvent(e.id(), e.connector(), e.account(), e.chatId(), e.chatName(), e.externalId(),
            e.eventType(), e.sender(), e.senderName(), e.originalAuthor(), e.forwarded(), e.quotedExternalId(),
            e.messageAt(), e.capturedAt(), e.receivedAt(), e.text(), byEvent.getOrDefault(e.id(), List.of()),
            cases.getOrDefault(e.id(), List.of()))).toList();
    }

    private Map<Long, List<CaseRef>> sameFileCases(String attachmentIds) {
        if (attachmentIds.isEmpty()) return Map.of();
        return jdbc.query("""
            SELECT DISTINCT a.id, c.id AS case_id, c.type FROM attachments a
            JOIN attachments b ON b.sha256 = a.sha256
            JOIN message_events eb ON eb.id = b.message_event_id
            JOIN message_events l ON l.connector = eb.connector AND l.account = eb.account AND l.chat_id = eb.chat_id
              AND l.external_id = eb.external_id
            JOIN case_messages cm ON cm.message_event_id = l.id AND cm.unlinked_at IS NULL
            JOIN cases c ON c.id = cm.case_id
            WHERE a.id IN (%s) ORDER BY a.id, c.id
            """.formatted(attachmentIds), (rs, row) -> Map.entry(rs.getLong("id"), new CaseRef(rs.getLong("case_id"),
                CaseService.code(CaseService.CaseType.valueOf(rs.getString("type")), rs.getLong("case_id")))))
            .stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    public List<Chat> chats() {
        return jdbc.query("SELECT * FROM authorized_chats ORDER BY active DESC, connector, name, chat_id",
            (rs, row) -> new Chat(rs.getString("connector"), rs.getString("chat_id"), rs.getString("name"),
                rs.getBoolean("active"), rs.getString("updated_at"), rs.getString("updated_by")));
    }

    /** Authorizes a chat or changes it; chats are deactivated, never deleted, so stored messages keep their origin. */
    public Chat saveChat(String connector, String chatId, String name, boolean active, String by) {
        jdbc.update("""
            INSERT INTO authorized_chats (connector, chat_id, name, active, updated_by) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (connector, chat_id) DO UPDATE SET name = excluded.name, active = excluded.active,
              updated_at = %s, updated_by = excluded.updated_by
            """.formatted(AuthController.NOW), connector, chatId, blank(name), active ? 1 : 0, by);
        return chats().stream().filter(c -> c.connector().equals(connector) && c.chatId().equals(chatId)).findFirst().orElseThrow();
    }

    /** Pending downloads of one connector whose next attempt is due, oldest first. */
    public List<PendingMedia> dueMedia(String connector, Instant now, int limit) {
        return jdbc.query("""
            SELECT a.id, e.connector, a.media_ref, a.sha256, a.size_bytes, a.mime_type, e.raw_json, a.attempts
            FROM attachments a JOIN message_events e ON e.id = a.message_event_id
            WHERE a.status = 'PENDING' AND e.connector = ? AND (a.next_attempt_at IS NULL OR a.next_attempt_at <= ?)
            ORDER BY a.id LIMIT ?
            """, (rs, row) -> {
                long size = rs.getLong("size_bytes");
                Long declared = rs.wasNull() ? null : size;
                return new PendingMedia(rs.getLong("id"), rs.getString("connector"), rs.getString("media_ref"),
                    rs.getString("sha256"), declared, rs.getString("mime_type"), rs.getString("raw_json"), rs.getInt("attempts"));
            }, connector, TIMESTAMP.format(now), limit);
    }

    /** The file is on the volume; sha256 and size are the ones computed from it. */
    public void mediaStored(long id, String storagePath, String sha256, long size, String mimeType) {
        jdbc.update("""
            UPDATE attachments SET status = 'AVAILABLE', storage_path = ?, sha256 = ?, size_bytes = ?,
              mime_type = coalesce(mime_type, ?), error = NULL, attempts = attempts + 1, next_attempt_at = NULL, updated_at = %s
            WHERE id = ?
            """.formatted(AuthController.NOW), storagePath, sha256, size, blank(mimeType), id);
    }

    /** next == null means no more automatic attempts: the attachment becomes FAILED until someone asks to retry. */
    public void mediaFailed(long id, String error, Instant next) {
        String message = error == null ? "Falha sem detalhe" : error.length() > 500 ? error.substring(0, 500) : error;
        jdbc.update("""
            UPDATE attachments SET status = ?, error = ?, attempts = attempts + 1, next_attempt_at = ?, updated_at = %s
            WHERE id = ?
            """.formatted(AuthController.NOW), next == null ? "FAILED" : "PENDING", message,
            next == null ? null : TIMESTAMP.format(next), id);
    }

    /**
     * A failed download goes back to the queue with a fresh attempt count; returns false if it was not FAILED.
     * Files of an imported export have no connector to fetch them from: they come back by importing again with the file.
     */
    public boolean retryMedia(long id) {
        return jdbc.update("""
            UPDATE attachments SET status = 'PENDING', attempts = 0, next_attempt_at = NULL, updated_at = %s
            WHERE id = ? AND status = 'FAILED'
              AND message_event_id NOT IN (SELECT id FROM message_events WHERE connector = ?)
            """.formatted(AuthController.NOW), id, ChatExportImporter.CONNECTOR) == 1;
    }

    public record StoredAttachment(long id, int position, String status) {}

    /** Attachments of one stored event, in message order. */
    public List<StoredAttachment> attachmentsOf(long eventId) {
        return jdbc.query("SELECT id, position, status FROM attachments WHERE message_event_id = ? ORDER BY position",
            (rs, row) -> new StoredAttachment(rs.getLong("id"), rs.getInt("position"), rs.getString("status")), eventId);
    }

    /** Whether the chat is authorized and active (true), deactivated (false) or unknown (empty). */
    public Optional<Boolean> chatActive(String connector, String chatId) {
        return jdbc.query("SELECT active FROM authorized_chats WHERE connector = ? AND chat_id = ?",
            (rs, row) -> rs.getBoolean("active"), connector, chatId).stream().findFirst();
    }

    public Optional<MediaFile> mediaFile(long id) {
        return jdbc.query("SELECT id, storage_path, mime_type, file_name FROM attachments WHERE id = ? AND status = 'AVAILABLE'",
            (rs, row) -> new MediaFile(rs.getLong("id"), rs.getString("storage_path"), rs.getString("mime_type"),
                rs.getString("file_name")), id).stream().findFirst();
    }

    private MessageEvent mapEvent(ResultSet rs, int row) throws SQLException {
        return new MessageEvent(rs.getLong("id"), rs.getString("connector"), rs.getString("account"), rs.getString("chat_id"),
            rs.getString("chat_name"), rs.getString("external_id"), rs.getString("event_type"), rs.getString("sender"),
            rs.getString("sender_name"), rs.getString("original_author"), rs.getBoolean("forwarded"), rs.getString("quoted_external_id"),
            rs.getString("message_at"), rs.getString("captured_at"), rs.getString("received_at"), rs.getString("text"), List.of(), List.of());
    }

    private Attachment mapAttachment(ResultSet rs) throws SQLException {
        long size = rs.getLong("size_bytes");
        Long sizeBytes = rs.wasNull() ? null : size;
        return new Attachment(rs.getLong("id"), rs.getInt("position"), rs.getString("kind"), rs.getString("mime_type"),
            rs.getString("file_name"), sizeBytes, rs.getString("sha256"), rs.getString("status"),
            rs.getString("error"), rs.getInt("attempts"), rs.getString("transcription"), List.of());
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
