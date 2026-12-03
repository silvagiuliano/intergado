package br.com.intergado.purchases;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Financial follow-up of a payment case: launched (Realtec), paid, written off and reconciled. The app records what a
 * person confirms, with evidence; it executes nothing. There is no required order, so a direct payment before the
 * Realtec entry fits. Recording before validation needs a note explaining the exception.
 */
@Service
public class ExecutionService {
    static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");

    public record Input(Integer version, String kind, String occurredOn, String responsible, String reference,
                        Long evidenceMessageId, String note) {}

    private final JdbcTemplate jdbc;
    private final CaseService cases;

    public ExecutionService(JdbcTemplate jdbc, CaseService cases) {
        this.jdbc = jdbc;
        this.cases = cases;
    }

    @Transactional
    public CaseService.Detail record(long id, Input input, String by) {
        CaseService.Detail detail = cases.get(id);
        CaseService.Summary current = detail.summary();
        if (input.version() == null || input.version() != current.version()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "O caso está na versão " + current.version() + ". Recarregue antes de registrar.");
        }
        if (!CaseService.CaseType.PAYMENT.name().equals(current.type())) {
            throw new IllegalArgumentException("Execução financeira só existe em casos de aprovação de pagamento.");
        }
        CaseService.ExecutionKind kind;
        try {
            kind = CaseService.ExecutionKind.valueOf(String.valueOf(input.kind()).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Etapa inválida: use LAUNCHED, PAID, WRITTEN_OFF ou RECONCILED.");
        }
        LocalDate occurred;
        try {
            occurred = LocalDate.parse(String.valueOf(input.occurredOn()).trim());
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("Informe a data em que aconteceu.");
        }
        if (occurred.isAfter(LocalDate.now(ZONE))) throw new IllegalArgumentException("A data não pode estar no futuro: registre só o que já aconteceu.");
        String responsible = blank(input.responsible());
        if (responsible == null || responsible.length() > 100) throw new IllegalArgumentException("Informe quem fez (até 100 caracteres).");
        String reference = blank(input.reference());
        if (reference != null && reference.length() > 200) throw new IllegalArgumentException("Referência: até 200 caracteres.");
        if (input.evidenceMessageId() != null && detail.messages().stream().noneMatch(m -> m.id() == input.evidenceMessageId())) {
            throw new IllegalArgumentException("A mensagem de evidência precisa estar vinculada ao caso.");
        }
        if (input.evidenceMessageId() == null && reference == null) {
            throw new IllegalArgumentException("Informe a evidência: uma mensagem do caso (comprovante) ou a referência (nº do lançamento, do comprovante ou do extrato).");
        }
        String note = blank(input.note());
        if (note != null && note.length() > 500) throw new IllegalArgumentException("Observação: até 500 caracteres.");
        if (note == null && !CaseService.Status.VALIDATED.name().equals(current.status())) {
            throw new IllegalArgumentException("O caso ainda não está validado. Explique na observação por que a etapa aconteceu antes (ex.: pagamento direto).");
        }
        jdbc.update("""
            INSERT INTO execution_events (case_id, version, kind, occurred_on, responsible, reference, evidence_message_id, note, recorded_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, id, current.version(), kind.name(), occurred.toString(), responsible, reference, input.evidenceMessageId(), note, by);
        touch(id, by);
        return cases.get(id);
    }

    /** Undoes a record that was wrong; the row stays with who undid it and why. */
    @Transactional
    public CaseService.Detail voidEvent(long id, long eventId, String reason, String by) {
        cases.get(id);
        String text = blank(reason);
        if (text == null || text.length() < 3 || text.length() > 500) throw new IllegalArgumentException("Informe o motivo (3 a 500 caracteres).");
        int changed = jdbc.update("""
            UPDATE execution_events SET voided_at = %s, voided_by = ?, void_reason = ? WHERE id = ? AND case_id = ? AND voided_at IS NULL
            """.formatted(AuthController.NOW), by, text, eventId, id);
        if (changed == 0) {
            Integer exists = jdbc.queryForObject("SELECT count(*) FROM execution_events WHERE id = ? AND case_id = ?", Integer.class, eventId, id);
            if (exists == null || exists == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Registro de execução não encontrado neste caso");
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Registro já desfeito.");
        }
        touch(id, by);
        return cases.get(id);
    }

    private void touch(long id, String by) {
        jdbc.update("UPDATE cases SET updated_at = %s, updated_by = ? WHERE id = ?".formatted(AuthController.NOW), by, id);
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
