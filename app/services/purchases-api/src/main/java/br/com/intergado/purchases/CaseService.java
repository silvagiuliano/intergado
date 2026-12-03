package br.com.intergado.purchases;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cases built from messages: a type, versioned fields and the messages used as evidence.
 * Versions are never changed; a correction adds one. The status is derived from the current version and the
 * evidence, so it cannot drift from the data. Decisions and reviews (step 4) will add the later statuses.
 */
@Service
public class CaseService {
    public enum Kind { TEXT, LONG_TEXT, MONEY, DATE }

    public record FieldDef(String name, String label, Kind kind, boolean required, int max, String help) {}

    public enum CaseType {
        PAYMENT("AP", "Aprovação de pagamento", List.of(
            new FieldDef("description", "Descrição", Kind.LONG_TEXT, true, 500, "O que está sendo pago."),
            new FieldDef("amount", "Valor (R$)", Kind.MONEY, true, 0, null),
            new FieldDef("payee", "Favorecido", Kind.TEXT, true, 200, "Quem recebe o pagamento."),
            new FieldDef("destination", "Destino / base", Kind.TEXT, true, 200, "Fazenda, obra ou base a que a despesa pertence."),
            new FieldDef("dueDate", "Vencimento", Kind.DATE, false, 0, null),
            new FieldDef("document", "Documento", Kind.TEXT, false, 200,
                "Nota, boleto ou \"sem nota\". Serviço sem nota segue com a evidência da conversa; falta de nota não é recusa."),
            new FieldDef("factDate", "Data do fato", Kind.DATE, false, 0, "Quando a despesa ocorreu, se diferente da data da mensagem."),
            new FieldDef("notes", "Observações", Kind.LONG_TEXT, false, 2000, null))),
        // Accepted by the tables; their fields come with flows 2 and 3.
        HERD("OC", "Ocorrência do rebanho", List.of()),
        PURCHASE("CO", "Compra / cotação", List.of());

        final String prefix;
        final String label;
        final List<FieldDef> fields;

        CaseType(String prefix, String label, List<FieldDef> fields) {
            this.prefix = prefix;
            this.label = label;
            this.fields = fields;
        }

        boolean available() {
            return !fields.isEmpty();
        }
    }

    public record TypeView(String key, String label, String prefix, boolean available, List<FieldDef> fields) {}

    public enum Status { AWAITING_DATA, AWAITING_DECISION }

    /** Why the case is not done yet, in words the panel and the agent can show as they are. */
    public record Pending(String code, String detail) {}

    public record Summary(long id, String code, String type, String status, List<Pending> pending, int version,
                          Map<String, String> fields, String assignee, int messageCount, String createdAt, String createdBy,
                          String updatedAt, String updatedBy) {}

    public record Version(int version, Map<String, String> fields, String reason, String createdAt, String createdBy) {}

    public record Detail(Summary summary, List<Version> versions, List<MessageStore.MessageEvent> messages) {}

    private static final TypeReference<LinkedHashMap<String, String>> FIELDS = new TypeReference<>() {};
    private static final int MAX_LIST = 500;

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final MessageStore messages;

    public CaseService(JdbcTemplate jdbc, JsonMapper json, MessageStore messages) {
        this.jdbc = jdbc;
        this.json = json;
        this.messages = messages;
    }

    public static List<TypeView> types() {
        return Arrays.stream(CaseType.values())
            .map(t -> new TypeView(t.name(), t.label, t.prefix, t.available(), t.fields)).toList();
    }

    @Transactional
    public Detail create(String typeName, Map<String, String> input, String reason, String assignee,
                         Collection<Long> messageIds, String by) {
        CaseType type = type(typeName);
        if (!type.available()) throw new IllegalArgumentException(type.label + " ainda não tem campos definidos.");
        Map<String, String> fields = normalize(type, input);
        String owner = assignee(assignee);
        List<Long> ids = existingMessages(messageIds);
        long id = jdbc.queryForObject("INSERT INTO cases (type, assignee, created_by, updated_by) VALUES (?, ?, ?, ?) RETURNING id",
            Long.class, type.name(), owner, by, by);
        jdbc.update("INSERT INTO case_versions (case_id, version, fields_json, reason, created_by) VALUES (?, 1, ?, ?, ?)",
            id, json.writeValueAsString(fields), blank(reason) == null ? "Criação do caso" : reason.trim(), by);
        for (long message : ids) link(id, message, by);
        return get(id);
    }

    /**
     * Replaces the fields with a new version. baseVersion must be the current one, so two people editing at once
     * do not overwrite each other. Unchanged fields add no version; a change of assignee alone adds none either.
     */
    @Transactional
    public Detail update(long id, int baseVersion, Map<String, String> input, String reason, String assignee, String by) {
        Summary current = summary(id);
        if (current.version() != baseVersion) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "O caso mudou para a versão " + current.version() + " enquanto você editava. Recarregue e refaça a alteração.");
        }
        CaseType type = CaseType.valueOf(current.type());
        Map<String, String> fields = normalize(type, input);
        String owner = assignee(assignee);
        boolean changed = !fields.equals(current.fields());
        if (changed) {
            if (blank(reason) == null || reason.trim().length() < 3) {
                throw new IllegalArgumentException("Informe o motivo da correção.");
            }
            jdbc.update("INSERT INTO case_versions (case_id, version, fields_json, reason, created_by) VALUES (?, ?, ?, ?, ?)",
                id, baseVersion + 1, json.writeValueAsString(fields), reason.trim(), by);
        }
        if (changed || !Objects.equals(owner, current.assignee())) {
            jdbc.update("UPDATE cases SET current_version = ?, assignee = ?, updated_at = %s, updated_by = ? WHERE id = ?"
                .formatted(AuthController.NOW), changed ? baseVersion + 1 : baseVersion, owner, by, id);
        }
        return get(id);
    }

    @Transactional
    public Detail link(long id, Collection<Long> messageIds, String by) {
        summary(id);
        List<Long> ids = existingMessages(messageIds);
        if (ids.isEmpty()) throw new IllegalArgumentException("Escolha ao menos uma mensagem.");
        for (long message : ids) link(id, message, by);
        touch(id, by);
        return get(id);
    }

    /** Removes a message from the evidence; the link row stays with who removed it and when. */
    @Transactional
    public Detail unlink(long id, long messageId, String by) {
        summary(id);
        // Any event of the same message may have been the linked one.
        int removed = jdbc.update("""
            UPDATE case_messages SET unlinked_at = %s, unlinked_by = ?
            WHERE case_id = ? AND unlinked_at IS NULL AND message_event_id IN (
              SELECT l.id FROM message_events l JOIN message_events e ON e.id = ?
              WHERE l.connector = e.connector AND l.account = e.account AND l.chat_id = e.chat_id AND l.external_id = e.external_id)
            """.formatted(AuthController.NOW), by, id, messageId);
        if (removed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Mensagem não está vinculada a este caso");
        touch(id, by);
        return get(id);
    }

    public List<Summary> list(String type, String status) {
        List<Object> params = new ArrayList<>();
        String where = "";
        if (blank(type) != null) {
            where = "WHERE c.type = ?";
            params.add(type(type).name());
        }
        params.add(MAX_LIST);
        List<Summary> cases = jdbc.query(SELECT + where + " ORDER BY c.updated_at DESC, c.id DESC LIMIT ?",
            this::mapSummary, params.toArray());
        Map<Long, Map<String, Integer>> media = mediaByCase(null);
        return cases.stream().map(c -> withPending(c, media.getOrDefault(c.id(), Map.of())))
            .filter(c -> blank(status) == null || c.status().equals(status)).toList();
    }

    public Detail get(long id) {
        Summary summary = withPending(summary(id), mediaByCase(id).getOrDefault(id, Map.of()));
        List<Version> versions = jdbc.query("SELECT * FROM case_versions WHERE case_id = ? ORDER BY version DESC",
            (rs, row) -> new Version(rs.getInt("version"), parse(rs.getString("fields_json")), rs.getString("reason"),
                rs.getString("created_at"), rs.getString("created_by")), id);
        return new Detail(summary, versions, messages.forCase(id));
    }

    static String code(CaseType type, long id) {
        return type.prefix + "-" + String.format("%03d", id);
    }

    private static final String SELECT = """
        SELECT c.*, v.fields_json,
          (SELECT count(*) FROM case_messages cm WHERE cm.case_id = c.id AND cm.unlinked_at IS NULL) AS message_count
        FROM cases c JOIN case_versions v ON v.case_id = c.id AND v.version = c.current_version
        """;

    private Summary summary(long id) {
        return jdbc.query(SELECT + " WHERE c.id = ?", this::mapSummary, id).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Caso não encontrado"));
    }

    private Summary mapSummary(ResultSet rs, int row) throws SQLException {
        CaseType type = CaseType.valueOf(rs.getString("type"));
        return new Summary(rs.getLong("id"), code(type, rs.getLong("id")), type.name(), null, List.of(),
            rs.getInt("current_version"), parse(rs.getString("fields_json")), rs.getString("assignee"), rs.getInt("message_count"),
            rs.getString("created_at"), rs.getString("created_by"), rs.getString("updated_at"), rs.getString("updated_by"));
    }

    /** Attachment counts by status in the evidence of each case (one case, or all when id is null). */
    private Map<Long, Map<String, Integer>> mediaByCase(Long id) {
        Map<Long, Map<String, Integer>> result = new HashMap<>();
        jdbc.query("""
            SELECT cm.case_id, a.status, count(DISTINCT a.id) AS total FROM case_messages cm
            JOIN message_events l ON l.id = cm.message_event_id
            JOIN message_events e ON l.connector = e.connector AND l.account = e.account AND l.chat_id = e.chat_id AND l.external_id = e.external_id
            JOIN attachments a ON a.message_event_id = e.id
            WHERE cm.unlinked_at IS NULL AND (? IS NULL OR cm.case_id = ?) GROUP BY cm.case_id, a.status
            """, rs -> {
                result.computeIfAbsent(rs.getLong("case_id"), k -> new HashMap<>()).put(rs.getString("status"), rs.getInt("total"));
            }, id, id);
        return result;
    }

    private Summary withPending(Summary c, Map<String, Integer> media) {
        CaseType type = CaseType.valueOf(c.type());
        List<Pending> pending = new ArrayList<>();
        List<String> missing = type.fields.stream().filter(f -> f.required() && !c.fields().containsKey(f.name()))
            .map(f -> f.label().replace(" (R$)", "").toLowerCase()).toList();
        if (!missing.isEmpty()) pending.add(new Pending("MISSING_DATA", "Falta " + String.join(", ", missing)));
        if (media.getOrDefault("FAILED", 0) > 0) {
            pending.add(new Pending("MEDIA_FAILED", media.get("FAILED") + " anexo(s) com falha no download"));
        }
        if (media.getOrDefault("PENDING", 0) > 0) {
            pending.add(new Pending("MEDIA_PENDING", media.get("PENDING") + " anexo(s) aguardando download"));
        }
        Status status = missing.isEmpty() ? Status.AWAITING_DECISION : Status.AWAITING_DATA;
        if (status == Status.AWAITING_DECISION) pending.add(new Pending("AWAITING_DECISION", "Nenhuma decisão registrada"));
        return new Summary(c.id(), c.code(), c.type(), status.name(), pending, c.version(), c.fields(), c.assignee(),
            c.messageCount(), c.createdAt(), c.createdBy(), c.updatedAt(), c.updatedBy());
    }

    /** Keeps only known fields, in definition order, with money as 1234.50 and dates as ISO; blank values are dropped. */
    static Map<String, String> normalize(CaseType type, Map<String, String> input) {
        Map<String, String> values = input == null ? Map.of() : input;
        List<String> unknown = values.keySet().stream()
            .filter(name -> type.fields.stream().noneMatch(f -> f.name().equals(name))).sorted().toList();
        if (!unknown.isEmpty()) throw new IllegalArgumentException("Campos desconhecidos: " + String.join(", ", unknown));
        Map<String, String> fields = new LinkedHashMap<>();
        for (FieldDef field : type.fields) {
            String value = blank(values.get(field.name()));
            if (value == null) continue;
            fields.put(field.name(), switch (field.kind()) {
                case MONEY -> money(field, value);
                case DATE -> date(field, value);
                case TEXT, LONG_TEXT -> {
                    if (value.length() > field.max()) throw new IllegalArgumentException(field.label() + ": no máximo " + field.max() + " caracteres");
                    yield value;
                }
            });
        }
        return fields;
    }

    /** Accepts 1234.5, 1234,50 and 1.234,50; never a negative or a third decimal place. */
    static String money(FieldDef field, String value) {
        String plain = value.replace("R$", "").replace(" ", "");
        if (plain.contains(",")) plain = plain.replace(".", "").replace(',', '.');
        if (!plain.matches("\\d{1,12}(\\.\\d{1,2})?")) {
            throw new IllegalArgumentException(field.label() + ": use um valor como 1.250,00");
        }
        return new BigDecimal(plain).setScale(2).toPlainString();
    }

    private static String date(FieldDef field, String value) {
        try {
            return LocalDate.parse(value).toString();
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException(field.label() + ": data inválida");
        }
    }

    private static CaseType type(String name) {
        try {
            return CaseType.valueOf(name == null ? "" : name.trim().toUpperCase());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Tipo de caso inválido: " + name);
        }
    }

    private String assignee(String email) {
        String value = blank(email);
        if (value == null) return null;
        String normalized = value.toLowerCase();
        Integer found = jdbc.queryForObject("SELECT count(*) FROM users WHERE email = ? AND active = 1", Integer.class, normalized);
        if (found == null || found == 0) throw new IllegalArgumentException("Responsável não é um usuário ativo: " + value);
        return normalized;
    }

    private List<Long> existingMessages(Collection<Long> ids) {
        if (ids == null) return List.of();
        List<Long> distinct = ids.stream().filter(Objects::nonNull).distinct().toList();
        List<Long> missing = distinct.stream().filter(id -> !messages.exists(id)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Mensagens não encontradas: " + missing.stream().map(String::valueOf).collect(Collectors.joining(", ")));
        }
        return distinct;
    }

    /** Links again after an unlink; a message already linked through another of its events is left alone. */
    private void link(long id, long messageId, String by) {
        Integer sameMessage = jdbc.queryForObject("""
            SELECT count(*) FROM case_messages cm JOIN message_events l ON l.id = cm.message_event_id JOIN message_events e ON e.id = ?
            WHERE cm.case_id = ? AND cm.unlinked_at IS NULL
              AND l.connector = e.connector AND l.account = e.account AND l.chat_id = e.chat_id AND l.external_id = e.external_id
            """, Integer.class, messageId, id);
        if (sameMessage != null && sameMessage > 0) return;
        jdbc.update("""
            INSERT INTO case_messages (case_id, message_event_id, linked_by) VALUES (?, ?, ?)
            ON CONFLICT (case_id, message_event_id) DO UPDATE SET linked_at = %s, linked_by = excluded.linked_by,
              unlinked_at = NULL, unlinked_by = NULL
            WHERE case_messages.unlinked_at IS NOT NULL
            """.formatted(AuthController.NOW), id, messageId, by);
    }

    private void touch(long id, String by) {
        jdbc.update("UPDATE cases SET updated_at = %s, updated_by = ? WHERE id = ?".formatted(AuthController.NOW), by, id);
    }

    private Map<String, String> parse(String text) {
        return Optional.ofNullable(text).map(t -> (Map<String, String>) json.readValue(t, FIELDS)).orElseGet(LinkedHashMap::new);
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
