package br.com.intergado.purchases;

import br.com.intergado.purchases.CaseService.CaseType;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Who may decide what (matriz de alçadas). One row per rule: a person, a case type, an optional scope matched against
 * the case destination and an optional maximum amount. The team has not validated the matrix yet, so a decision
 * outside it is recorded with a warning and still counts.
 */
@Service
public class ApproverService {
    public record Approver(long id, String name, String phone, String email, String caseType, String scope, String maxAmount,
                           boolean active, String updatedAt, String updatedBy) {}

    public record Input(String name, String phone, String email, String caseType, String scope, String maxAmount, Boolean active) {}

    public enum Competence { MATCH, NO_MATCH, NO_MATRIX }

    public record Check(Competence competence, String note) {}

    private static final CaseService.FieldDef LIMIT = new CaseService.FieldDef("maxAmount", "Limite", CaseService.Kind.MONEY, false, false, 0, null);

    private final JdbcTemplate jdbc;

    public ApproverService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Approver> list() {
        return jdbc.query("SELECT * FROM approvers ORDER BY active DESC, case_type, name, id", (rs, row) -> new Approver(
            rs.getLong("id"), rs.getString("name"), rs.getString("phone"), rs.getString("email"), rs.getString("case_type"),
            rs.getString("scope"), rs.getString("max_amount"), rs.getBoolean("active"), rs.getString("updated_at"), rs.getString("updated_by")));
    }

    public Optional<Approver> find(long id) {
        return list().stream().filter(a -> a.id() == id).findFirst();
    }

    /** Creates (id == null) or changes a rule. Rules are deactivated, never deleted: decisions point at them. */
    public Approver save(Long id, Input input, String by) {
        String name = blank(input.name());
        if (name == null || name.length() > 100) throw new IllegalArgumentException("Informe o nome (até 100 caracteres).");
        String phone = blank(input.phone()) == null ? null : input.phone().replaceAll("\\D", "");
        if (phone != null && !phone.matches("\\d{10,15}")) throw new IllegalArgumentException("Telefone: DDI + DDD + número, só dígitos.");
        String email = blank(input.email()) == null ? null : input.email().trim().toLowerCase(Locale.ROOT);
        if (email != null && !email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw new IllegalArgumentException("E-mail inválido.");
        if (phone == null && email == null) throw new IllegalArgumentException("Informe telefone ou e-mail: é por eles que a decisão é reconhecida.");
        CaseType type;
        try {
            type = CaseType.valueOf(String.valueOf(input.caseType()).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Tipo de caso inválido.");
        }
        String scope = blank(input.scope());
        if (scope != null && scope.length() > 200) throw new IllegalArgumentException("Escopo: até 200 caracteres.");
        String max = blank(input.maxAmount()) == null ? null : CaseService.money(LIMIT, input.maxAmount().trim());
        boolean active = !Boolean.FALSE.equals(input.active());
        if (id == null) {
            long created = jdbc.queryForObject("""
                INSERT INTO approvers (name, phone, email, case_type, scope, max_amount, active, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, name, phone, email, type.name(), scope, max, active ? 1 : 0, by);
            return find(created).orElseThrow();
        }
        int changed = jdbc.update("""
            UPDATE approvers SET name = ?, phone = ?, email = ?, case_type = ?, scope = ?, max_amount = ?, active = ?,
              updated_at = %s, updated_by = ? WHERE id = ?
            """.formatted(AuthController.NOW), name, phone, email, type.name(), scope, max, active ? 1 : 0, by, id);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Regra de alçada não encontrada");
        return find(id).orElseThrow();
    }

    /**
     * Checks a decision author against the active rules of the case type. The person is the chosen rule (approver)
     * or anyone whose rules share the phone of the message sender.
     */
    public Check check(CaseType type, Map<String, String> fields, Approver chosen, String phone, String name) {
        List<Approver> rules = list().stream().filter(a -> a.active() && a.caseType().equals(type.name())).toList();
        if (rules.isEmpty()) {
            return new Check(Competence.NO_MATRIX, "Matriz de alçadas sem regras para " + type.label.toLowerCase(Locale.ROOT) + "; decisão registrada sem conferência.");
        }
        Set<String> phones = new HashSet<>(phoneVariants(phone));
        if (chosen != null) phones.addAll(phoneVariants(chosen.phone()));
        List<Approver> person = rules.stream()
            .filter(a -> (chosen != null && a.id() == chosen.id()) || phoneVariants(a.phone()).stream().anyMatch(phones::contains)
                || (chosen != null && chosen.email() != null && chosen.email().equals(a.email())))
            .toList();
        String who = name != null ? name : chosen != null ? chosen.name() : "O autor";
        if (person.isEmpty()) return new Check(Competence.NO_MATCH, who + " não está na matriz de alçadas.");
        String destination = fields.get("destination");
        BigDecimal amount = fields.get("amount") == null ? null : new BigDecimal(fields.get("amount"));
        Optional<Approver> covering = person.stream().filter(a -> covers(a, destination, amount)).findFirst();
        if (covering.isPresent()) return new Check(Competence.MATCH, "Dentro da alçada: " + describe(covering.get()) + ".");
        return new Check(Competence.NO_MATCH, who + " tem alçada para " + person.stream().map(ApproverService::describe)
            .collect(Collectors.joining("; ")) + ", fora deste caso.");
    }

    static boolean covers(Approver rule, String destination, BigDecimal amount) {
        boolean scope = rule.scope() == null || (destination != null && plain(destination).contains(plain(rule.scope())));
        boolean limit = rule.maxAmount() == null || (amount != null && amount.compareTo(new BigDecimal(rule.maxAmount())) <= 0);
        return scope && limit;
    }

    static String describe(Approver rule) {
        return (rule.scope() == null ? "qualquer destino" : rule.scope())
            + (rule.maxAmount() == null ? ", sem limite" : ", até R$ " + brl(rule.maxAmount()));
    }

    /** 5000.00 -> 5.000,00 */
    static String brl(String amount) {
        DecimalFormat format = new DecimalFormat("#,##0.00", DecimalFormatSymbols.getInstance(new Locale("pt", "BR")));
        return format.format(new BigDecimal(amount));
    }

    /** Digits only; a Brazilian mobile is matched with and without the ninth digit, as WhatsApp ids vary. */
    static Set<String> phoneVariants(String value) {
        if (value == null) return Set.of();
        String digits = value.split("@")[0].replaceAll("\\D", "");
        if (digits.isEmpty()) return Set.of();
        Set<String> variants = new HashSet<>(Set.of(digits));
        if (digits.startsWith("55") && digits.length() == 13 && digits.charAt(4) == '9') variants.add(digits.substring(0, 4) + digits.substring(5));
        if (digits.startsWith("55") && digits.length() == 12) variants.add(digits.substring(0, 4) + "9" + digits.substring(4));
        return variants;
    }

    private static String plain(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).trim();
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
