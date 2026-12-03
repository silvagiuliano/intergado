package br.com.intergado.purchases;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Possible duplicates: the same file (sha256) in the evidence of two cases, or sent in two different messages of one
 * case. A hash shows equal content, not the same expense, so the signal never merges or blocks anything; someone
 * looks at it and records what they found. Signals are computed from the links, so unlinking a message removes them.
 */
@Service
public class DuplicateService {
    /** otherCaseId == the case itself: the file was sent more than once in this case. reviewedAt null: still open. */
    public record Flag(String sha256, String fileName, long otherCaseId, String otherCode, String reviewedBy, String reviewedAt,
                       String note) {}

    /** Each attachment of a linked message, by case: the same message counts once even when several cases use it. */
    private static final String FILES = """
        WITH files AS (
          SELECT DISTINCT cm.case_id, a.sha256, a.file_name, e.chat_id, e.external_id
          FROM case_messages cm
          JOIN message_events l ON l.id = cm.message_event_id
          JOIN message_events e ON e.connector = l.connector AND e.account = l.account AND e.chat_id = l.chat_id
            AND e.external_id = l.external_id
          JOIN attachments a ON a.message_event_id = e.id
          WHERE cm.unlinked_at IS NULL AND a.sha256 IS NOT NULL)
        """;

    private final JdbcTemplate jdbc;

    public DuplicateService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Flags of one case, or of every case when caseId is null, ordered by case, file and other case. */
    public Map<Long, List<Flag>> flags(Long caseId) {
        return jdbc.query(FILES + """
            SELECT f.case_id, f.sha256, min(coalesce(f.file_name, g.file_name)) AS file_name, g.case_id AS other_case_id,
              c.type AS other_type, r.reviewed_by, r.reviewed_at, r.note
            FROM files f
            JOIN files g ON g.sha256 = f.sha256 AND (g.case_id <> f.case_id OR g.chat_id <> f.chat_id OR g.external_id <> f.external_id)
            JOIN cases c ON c.id = g.case_id
            LEFT JOIN flag_reviews r ON r.case_id = f.case_id AND r.sha256 = f.sha256 AND r.other_case_id = g.case_id
            WHERE (? IS NULL OR f.case_id = ?)
            GROUP BY f.case_id, f.sha256, g.case_id
            ORDER BY f.case_id, f.sha256, g.case_id
            """, (rs, row) -> Map.entry(rs.getLong("case_id"), new Flag(rs.getString("sha256"), rs.getString("file_name"),
                rs.getLong("other_case_id"), CaseService.code(CaseService.CaseType.valueOf(rs.getString("other_type")), rs.getLong("other_case_id")),
                rs.getString("reviewed_by"), rs.getString("reviewed_at"), rs.getString("note"))), caseId, caseId)
            .stream().collect(Collectors.groupingBy(Map.Entry::getKey, LinkedHashMap::new,
                Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    /** Records that someone looked at the signal. Between two cases it counts for both. */
    @Transactional
    public void review(long caseId, String sha256, Long otherCaseId, String note, String by) {
        long other = otherCaseId == null ? caseId : otherCaseId;
        Flag flag = flags(caseId).getOrDefault(caseId, List.of()).stream()
            .filter(f -> f.sha256().equals(sha256) && f.otherCaseId() == other).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Sinal de duplicidade não encontrado neste caso"));
        if (flag.reviewedAt() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Sinal já conferido por " + flag.reviewedBy() + ".");
        }
        String text = note == null ? "" : note.trim();
        if (text.length() < 3 || text.length() > 500) {
            throw new IllegalArgumentException("Diga o que foi conferido (3 a 500 caracteres): por exemplo, despesas diferentes ou reenvio do mesmo boleto.");
        }
        String insert = """
            INSERT INTO flag_reviews (case_id, sha256, other_case_id, note, reviewed_by) VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (case_id, sha256, other_case_id) DO NOTHING
            """;
        jdbc.update(insert, caseId, sha256, other, text, by);
        if (other != caseId) jdbc.update(insert, other, sha256, caseId, text, by);
    }
}
