package br.com.intergado.purchases;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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
 * evidence, decisions and reviews, so it cannot drift from the data.
 */
@Service
public class CaseService {
    public enum Kind { TEXT, LONG_TEXT, MONEY, DATE }

    /** relevant: a change in this field invalidates the decision (value or scope); any change needs a new review. */
    public record FieldDef(String name, String label, Kind kind, boolean required, boolean relevant, int max, String help) {}

    public enum CaseType {
        PAYMENT("AP", "Aprovação de pagamento", "AUTHORIZE_PAYMENT", List.of(
            new FieldDef("description", "Descrição", Kind.LONG_TEXT, true, true, 500, "O que está sendo pago."),
            new FieldDef("amount", "Valor (R$)", Kind.MONEY, true, true, 0, null),
            new FieldDef("payee", "Favorecido", Kind.TEXT, true, true, 200, "Quem recebe o pagamento."),
            new FieldDef("destination", "Destino / base", Kind.TEXT, true, true, 200,
                "Fazenda, obra ou base a que a despesa pertence. É comparado com o escopo da matriz de alçadas."),
            new FieldDef("dueDate", "Vencimento", Kind.DATE, false, false, 0, null),
            new FieldDef("document", "Documento", Kind.TEXT, false, false, 200,
                "Nota, boleto ou \"sem nota\". Serviço sem nota segue com a evidência da conversa; falta de nota não é recusa."),
            new FieldDef("factDate", "Data do fato", Kind.DATE, false, false, 0, "Quando a despesa ocorreu, se diferente da data da mensagem."),
            new FieldDef("notes", "Observações", Kind.LONG_TEXT, false, false, 2000, null))),
        // Accepted by the tables; their fields come with flows 2 and 3.
        HERD("OC", "Ocorrência do rebanho", "CONFIRM_OCCURRENCE", List.of()),
        PURCHASE("CO", "Compra / cotação", "CHOOSE_QUOTE", List.of());

        final String prefix;
        final String label;
        /** What an approval authorizes. A purchase approval is not a payment approval. */
        final String action;
        final List<FieldDef> fields;

        CaseType(String prefix, String label, String action, List<FieldDef> fields) {
            this.prefix = prefix;
            this.label = label;
            this.action = action;
            this.fields = fields;
        }

        boolean available() {
            return !fields.isEmpty();
        }
    }

    public record TypeView(String key, String label, String prefix, boolean available, List<FieldDef> fields) {}

    /**
     * VALIDATED needs, for the current version, an approval in force and a review. REFUSED is an outcome, not a pending.
     * Missing data comes first: no decision makes an incomplete record valid.
     */
    public enum Status { AWAITING_DATA, AWAITING_DECISION, AWAITING_REVIEW, REFUSED, VALIDATED }

    public enum Result { APPROVED, REFUSED, CANCELLED }

    /** Why the case is not done yet, in words the panel and the agent can show as they are. DECISION_WARNING does not block. */
    public record Pending(String code, String detail) {}

    public record Decision(long id, int version, String action, String result, String authorName, String authorPhone,
                           Long approverId, String competence, String competenceNote, Long evidenceMessageId,
                           String decidedAt, String note, String recordedAt, String recordedBy) {}

    public record Review(long id, int version, String reviewedBy, String reviewedAt, String note) {}

    public enum ExecutionKind { LAUNCHED, PAID, WRITTEN_OFF, RECONCILED }

    /** A step of the financial follow-up (Realtec entry, payment, write-off, reconciliation) confirmed by someone. */
    public record Execution(long id, int version, String kind, String occurredOn, String responsible, String reference,
                            Long evidenceMessageId, String note, String recordedAt, String recordedBy, String voidedAt,
                            String voidedBy, String voidReason) {}

    /**
     * decision: the one in force for the current version (null when none); review: the review of the current version.
     * execution: the latest step of each kind still in force. flags: duplicate signals, open and reviewed.
     */
    public record Summary(long id, String code, String type, String status, List<Pending> pending, int version,
                          Map<String, String> fields, String assignee, int messageCount, String createdAt, String createdBy,
                          String updatedAt, String updatedBy, Decision decision, Review review,
                          Map<String, Execution> execution, List<DuplicateService.Flag> flags) {}

    public record Version(int version, Map<String, String> fields, String reason, String createdAt, String createdBy) {}

    /** A reply that quotes a question; open while no decision uses it as evidence or was recorded after it arrived. */
    public record Answer(long messageId, String sender, String senderName, String text, String messageAt, String receivedAt,
                         boolean open) {}

    /** A question sent on WhatsApp from the case, with the replies that quote it (only those still linked). */
    public record Question(long id, int version, String chatId, String chatName, String text, String sentAt, String sentBy,
                           List<Answer> answers) {}

    public record Detail(Summary summary, List<Version> versions, List<MessageStore.MessageEvent> messages,
                         List<Decision> decisions, List<Review> reviews, List<Question> questions, List<Execution> executions) {}

    public record DecisionInput(Integer version, String result, Long approverId, String authorName, Long evidenceMessageId,
                                Instant decidedAt, String note) {}

    private static final TypeReference<LinkedHashMap<String, String>> FIELDS = new TypeReference<>() {};
    private static final int MAX_LIST = 500;

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final MessageStore messages;
    private final ApproverService approvers;
    private final DuplicateService duplicates;

    public CaseService(JdbcTemplate jdbc, JsonMapper json, MessageStore messages, ApproverService approvers, DuplicateService duplicates) {
        this.jdbc = jdbc;
        this.json = json;
        this.messages = messages;
        this.approvers = approvers;
        this.duplicates = duplicates;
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
        Facts facts = facts(null);
        return cases.stream().map(c -> withState(c, facts))
            .filter(c -> blank(status) == null || c.status().equals(status)).toList();
    }

    public Detail get(long id) {
        Summary base = summary(id);
        Facts facts = facts(id);
        return new Detail(withState(base, facts), facts.versions().getOrDefault(id, List.of()), messages.forCase(id),
            newestFirst(facts.decisions().getOrDefault(id, List.of())), newestFirst(facts.reviews().getOrDefault(id, List.of())),
            newestFirst(questions(facts, id)), newestFirst(facts.executions().getOrDefault(id, List.of())));
    }

    /**
     * Records a business decision on the current version. The author is a rule of the matrix, a name, or the sender of
     * the evidence message, which must already be linked to the case. CANCELLED withdraws the decision in force.
     */
    @Transactional
    public Detail decide(long id, DecisionInput input, String by) {
        Detail detail = get(id);
        Summary current = detail.summary();
        requireCurrent(current, input.version());
        Result result;
        try {
            result = Result.valueOf(String.valueOf(input.result()).trim().toUpperCase());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Resultado inválido: use APPROVED, REFUSED ou CANCELLED.");
        }
        if (result == Result.CANCELLED && current.decision() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Não há decisão vigente para cancelar.");
        }
        MessageStore.MessageEvent evidence = null;
        if (input.evidenceMessageId() != null) {
            evidence = detail.messages().stream().filter(m -> m.id() == input.evidenceMessageId()).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("A mensagem de evidência precisa estar vinculada ao caso."));
        }
        ApproverService.Approver chosen = input.approverId() == null ? null : approvers.find(input.approverId())
            .filter(ApproverService.Approver::active)
            .orElseThrow(() -> new IllegalArgumentException("Regra de alçada não encontrada ou inativa."));
        String name = blank(input.authorName());
        if (name == null && chosen != null) name = chosen.name();
        if (name == null && evidence != null) name = evidence.senderName() != null ? evidence.senderName() : evidence.sender().split("@")[0];
        if (name == null) throw new IllegalArgumentException("Informe quem decidiu: uma pessoa da matriz, um nome ou a mensagem com a decisão.");
        if (name.length() > 100) throw new IllegalArgumentException("Nome de quem decidiu: até 100 caracteres.");
        String note = blank(input.note());
        if (note != null && note.length() > 500) throw new IllegalArgumentException("Observação: até 500 caracteres.");
        // The sender of the evidence identifies the person; our own number (account) is never the decision author.
        String phone = evidence != null && !evidence.sender().equals(evidence.account()) ? evidence.sender().split("@")[0]
            : chosen != null ? chosen.phone() : null;
        CaseType type = CaseType.valueOf(current.type());
        ApproverService.Check check = approvers.check(type, current.fields(), chosen, phone, name);
        Instant decidedAt = input.decidedAt() != null ? input.decidedAt()
            : evidence != null ? Instant.parse(evidence.messageAt()) : Instant.now();
        jdbc.update("""
            INSERT INTO decisions (case_id, version, action, result, author_name, author_phone, approver_id, competence,
              competence_note, evidence_message_id, decided_at, note, recorded_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, id, current.version(), type.action, result.name(), name, phone, chosen == null ? null : chosen.id(),
            check.competence().name(), check.note(), evidence == null ? null : evidence.id(),
            MessageStore.TIMESTAMP.format(decidedAt), note, by);
        touch(id, by);
        return get(id);
    }

    /** The logged user confirms that fields and evidence of the current version are right. One review per version. */
    @Transactional
    public Detail review(long id, Integer version, String note, String by) {
        Summary current = get(id).summary();
        requireCurrent(current, version);
        if (Status.AWAITING_DATA.name().equals(current.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Complete os dados obrigatórios antes de revisar.");
        }
        if (current.review() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "A versão " + current.version() + " já foi revisada por " + current.review().reviewedBy() + ".");
        }
        String text = blank(note);
        if (text != null && text.length() > 500) throw new IllegalArgumentException("Observação: até 500 caracteres.");
        jdbc.update("INSERT INTO reviews (case_id, version, reviewed_by, note) VALUES (?, ?, ?, ?)", id, current.version(), by, text);
        touch(id, by);
        return get(id);
    }

    private static void requireCurrent(Summary current, Integer version) {
        if (version == null || version != current.version()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "O caso está na versão " + current.version() + ". Recarregue antes de registrar.");
        }
    }

    /** Versions (newest first), decisions and reviews (oldest first) and attachment counts of one case, or of all. */
    private record Facts(Map<Long, List<Version>> versions, Map<Long, List<Decision>> decisions,
                         Map<Long, List<Review>> reviews, Map<Long, Map<String, Integer>> media,
                         Map<Long, List<Question>> questions, Map<Long, List<Execution>> executions,
                         Map<Long, List<DuplicateService.Flag>> flags) {}

    private Facts facts(Long id) {
        Map<Long, List<Version>> versions = group(jdbc.query(
            "SELECT * FROM case_versions WHERE (? IS NULL OR case_id = ?) ORDER BY case_id, version DESC",
            (rs, row) -> Map.entry(rs.getLong("case_id"), new Version(rs.getInt("version"), parse(rs.getString("fields_json")),
                rs.getString("reason"), rs.getString("created_at"), rs.getString("created_by"))), id, id));
        Map<Long, List<Decision>> decisions = group(jdbc.query(
            "SELECT * FROM decisions WHERE (? IS NULL OR case_id = ?) ORDER BY case_id, id",
            (rs, row) -> Map.entry(rs.getLong("case_id"), new Decision(rs.getLong("id"), rs.getInt("version"), rs.getString("action"),
                rs.getString("result"), rs.getString("author_name"), rs.getString("author_phone"), nullableLong(rs, "approver_id"),
                rs.getString("competence"), rs.getString("competence_note"), nullableLong(rs, "evidence_message_id"),
                rs.getString("decided_at"), rs.getString("note"), rs.getString("recorded_at"), rs.getString("recorded_by"))), id, id));
        Map<Long, List<Review>> reviews = group(jdbc.query(
            "SELECT * FROM reviews WHERE (? IS NULL OR case_id = ?) ORDER BY case_id, id",
            (rs, row) -> Map.entry(rs.getLong("case_id"), new Review(rs.getLong("id"), rs.getInt("version"),
                rs.getString("reviewed_by"), rs.getString("reviewed_at"), rs.getString("note"))), id, id));
        // Replies: messages still linked to the case that quote one of its questions, never our own (the account).
        Map<Long, List<Map.Entry<Long, Answer>>> replies = new HashMap<>();
        jdbc.query("""
            SELECT q.id AS question_id, e.id, e.sender, e.sender_name, e.text, e.message_at, e.received_at FROM case_questions q
            JOIN message_events e ON e.connector = q.connector AND e.chat_id = q.chat_id AND e.quoted_external_id = q.external_id
            WHERE e.event_type = 'NEW' AND e.sender <> e.account AND (? IS NULL OR q.case_id = ?)
              AND EXISTS (SELECT 1 FROM case_messages cm JOIN message_events l ON l.id = cm.message_event_id
                          WHERE cm.case_id = q.case_id AND cm.unlinked_at IS NULL AND l.connector = e.connector
                            AND l.account = e.account AND l.chat_id = e.chat_id AND l.external_id = e.external_id)
            ORDER BY e.message_at, e.id
            """, rs -> {
                replies.computeIfAbsent(rs.getLong("question_id"), k -> new ArrayList<>()).add(Map.entry(rs.getLong("id"),
                    new Answer(rs.getLong("id"), rs.getString("sender"), rs.getString("sender_name"), rs.getString("text"),
                        rs.getString("message_at"), rs.getString("received_at"), false)));
            }, id, id);
        Map<Long, List<Question>> questions = group(jdbc.query("""
            SELECT q.*, c.name AS chat_name FROM case_questions q
            LEFT JOIN authorized_chats c ON c.connector = q.connector AND c.chat_id = q.chat_id
            WHERE (? IS NULL OR q.case_id = ?) ORDER BY q.case_id, q.id
            """, (rs, row) -> {
                long caseId = rs.getLong("case_id");
                List<Decision> recorded = decisions.getOrDefault(caseId, List.of());
                List<Answer> answers = replies.getOrDefault(rs.getLong("id"), List.of()).stream().map(Map.Entry::getValue)
                    .map(a -> new Answer(a.messageId(), a.sender(), a.senderName(), a.text(), a.messageAt(), a.receivedAt(),
                        recorded.stream().noneMatch(d -> Objects.equals(d.evidenceMessageId(), a.messageId())
                            || d.recordedAt().compareTo(a.receivedAt()) > 0)))
                    .toList();
                return Map.entry(caseId, new Question(rs.getLong("id"), rs.getInt("version"), rs.getString("chat_id"),
                    rs.getString("chat_name"), rs.getString("text"), rs.getString("sent_at"), rs.getString("sent_by"), answers));
            }, id, id));
        Map<Long, List<Execution>> executions = group(jdbc.query(
            "SELECT * FROM execution_events WHERE (? IS NULL OR case_id = ?) ORDER BY case_id, id",
            (rs, row) -> Map.entry(rs.getLong("case_id"), new Execution(rs.getLong("id"), rs.getInt("version"), rs.getString("kind"),
                rs.getString("occurred_on"), rs.getString("responsible"), rs.getString("reference"), nullableLong(rs, "evidence_message_id"),
                rs.getString("note"), rs.getString("recorded_at"), rs.getString("recorded_by"), rs.getString("voided_at"),
                rs.getString("voided_by"), rs.getString("void_reason"))), id, id));
        return new Facts(versions, decisions, reviews, mediaByCase(id), questions, executions, duplicates.flags(id));
    }

    private static List<Question> questions(Facts facts, long id) {
        return facts.questions().getOrDefault(id, List.of());
    }

    private static <T> List<T> newestFirst(List<T> oldestFirst) {
        List<T> copy = new ArrayList<>(oldestFirst);
        Collections.reverse(copy);
        return copy;
    }

    private static <T> Map<Long, List<T>> group(List<Map.Entry<Long, T>> rows) {
        return rows.stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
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
            rs.getString("created_at"), rs.getString("created_by"), rs.getString("updated_at"), rs.getString("updated_by"), null, null,
            Map.of(), List.of());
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

    private Summary withState(Summary c, Facts facts) {
        CaseType type = CaseType.valueOf(c.type());
        Map<String, Integer> media = facts.media().getOrDefault(c.id(), Map.of());
        List<Version> versions = facts.versions().getOrDefault(c.id(), List.of());
        List<Decision> decisions = facts.decisions().getOrDefault(c.id(), List.of());
        Review review = facts.reviews().getOrDefault(c.id(), List.of()).stream()
            .filter(r -> r.version() == c.version()).findFirst().orElse(null);

        // A decision holds for the versions with the same value and scope as the current one, back to the last change.
        Map<String, String> relevant = relevant(type, c.fields());
        Set<Integer> sameScope = new HashSet<>();
        for (Version v : versions) {
            if (v.version() > c.version()) continue;
            if (!relevant(type, v.fields()).equals(relevant)) break;
            sameScope.add(v.version());
        }
        Decision last = decisions.stream().filter(d -> sameScope.contains(d.version())).reduce((a, b) -> b).orElse(null);
        Decision inForce = last == null || Result.CANCELLED.name().equals(last.result()) ? null : last;
        boolean outdated = decisions.stream().anyMatch(d -> !sameScope.contains(d.version()));

        List<Question> questions = facts.questions().getOrDefault(c.id(), List.of());
        List<Answer> open = questions.stream().flatMap(q -> q.answers().stream()).filter(Answer::open).toList();
        boolean unanswered = questions.stream().anyMatch(q -> sameScope.contains(q.version()) && q.answers().isEmpty());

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

        Status status;
        if (!missing.isEmpty()) {
            status = Status.AWAITING_DATA;
        } else if (inForce == null) {
            status = Status.AWAITING_DECISION;
            String why = last != null ? "Decisão cancelada; falta nova decisão"
                : outdated ? "Valor ou escopo mudou depois da última decisão; falta decisão para a versão " + c.version()
                : "Nenhuma decisão registrada";
            if (open.isEmpty() && unanswered) why += "; pergunta enviada no WhatsApp, sem resposta";
            pending.add(new Pending("AWAITING_DECISION", why));
        } else if (Result.REFUSED.name().equals(inForce.result())) {
            status = Status.REFUSED;
        } else if (review == null) {
            status = Status.AWAITING_REVIEW;
            pending.add(new Pending("AWAITING_REVIEW", "Aprovado por " + inForce.authorName() + "; falta a revisão da versão " + c.version()));
        } else {
            status = Status.VALIDATED;
        }
        if (!open.isEmpty()) {
            Answer first = open.get(0);
            String who = first.senderName() != null ? first.senderName() : first.sender().split("@")[0];
            pending.add(new Pending("ANSWER_RECEIVED", open.size() == 1
                ? "Resposta de " + who + " à pergunta: \u201c" + shorten(first.text(), 80) + "\u201d; registre a decisão"
                : open.size() + " respostas à pergunta no WhatsApp; registre a decisão"));
        }
        if (inForce != null && Result.APPROVED.name().equals(inForce.result()) && !"MATCH".equals(inForce.competence())) {
            pending.add(new Pending("DECISION_WARNING", "Aviso: " + inForce.competenceNote()));
        }

        List<DuplicateService.Flag> flags = facts.flags().getOrDefault(c.id(), List.of());
        List<DuplicateService.Flag> openFlags = flags.stream().filter(f -> f.reviewedAt() == null).toList();
        if (openFlags.size() == 1) {
            DuplicateService.Flag f = openFlags.get(0);
            String file = f.fileName() == null ? "O mesmo arquivo" : "O arquivo " + f.fileName();
            pending.add(new Pending("DUPLICATE_FILE", f.otherCaseId() == c.id()
                ? file + " foi enviado mais de uma vez neste caso; confira se é reenvio"
                : file + " também está em " + f.otherCode() + "; confira se é a mesma despesa"));
        } else if (openFlags.size() > 1) {
            pending.add(new Pending("DUPLICATE_FILE", openFlags.size() + " sinais de arquivo repetido; confira se há despesa em dobro"));
        }

        // Steps in force: the latest of each kind not voided. Paying before validation is allowed, but shows.
        Map<String, Execution> execution = new java.util.TreeMap<>(java.util.Comparator.comparing(k -> ExecutionKind.valueOf(k).ordinal()));
        for (Execution e : facts.executions().getOrDefault(c.id(), List.of())) if (e.voidedAt() == null) execution.put(e.kind(), e);
        if (!execution.isEmpty() && status != Status.VALIDATED) {
            pending.add(new Pending("EXECUTION_WARNING", "Execução registrada (" + execution.keySet().stream().map(CaseService::executionLabel)
                .collect(Collectors.joining(", ")) + ") sem o caso validado"));
        }
        return new Summary(c.id(), c.code(), c.type(), status.name(), pending, c.version(), c.fields(), c.assignee(),
            c.messageCount(), c.createdAt(), c.createdBy(), c.updatedAt(), c.updatedBy(), inForce, review, execution, flags);
    }

    static String executionLabel(String kind) {
        return switch (ExecutionKind.valueOf(kind)) {
            case LAUNCHED -> "lançado";
            case PAID -> "pago";
            case WRITTEN_OFF -> "baixado";
            case RECONCILED -> "conciliado";
        };
    }

    private static Map<String, String> relevant(CaseType type, Map<String, String> fields) {
        Map<String, String> result = new HashMap<>();
        for (FieldDef f : type.fields) if (f.relevant() && fields.get(f.name()) != null) result.put(f.name(), fields.get(f.name()));
        return result;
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

    private static String shorten(String text, int size) {
        if (text == null) return "";
        String line = text.replaceAll("\\s+", " ").trim();
        return line.length() > size ? line.substring(0, size) + "\u2026" : line;
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
