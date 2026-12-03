package br.com.intergado.purchases;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Asks on WhatsApp whether a payment may be recorded as authorized, in a chat whose capture is authorized, and keeps
 * the id of the sent message. A reply quoting it is linked to the case (MessageStore) and waits for someone to
 * record the decision: the reply alone never approves anything.
 */
@Service
public class QuestionService {
    private static final Logger log = LoggerFactory.getLogger(QuestionService.class);
    static final String CONNECTOR = "evolution";

    public record Chat(String chatId, String name) {}

    /** What would be sent and where; chatId is the suggested chat (the one of the latest linked message), or null. */
    public record Preview(String text, List<Chat> chats, String chatId) {}

    private final JdbcTemplate jdbc;
    private final CaseService cases;
    private final MessageStore messages;
    private final EvolutionClient evolution;

    public QuestionService(JdbcTemplate jdbc, CaseService cases, MessageStore messages, EvolutionClient evolution) {
        this.jdbc = jdbc;
        this.cases = cases;
        this.messages = messages;
        this.evolution = evolution;
    }

    public Preview preview(long id) {
        CaseService.Detail detail = cases.get(id);
        List<Chat> chats = chats();
        String suggested = detail.messages().stream().filter(m -> CONNECTOR.equals(m.connector()))
            .max(Comparator.comparing(MessageStore.MessageEvent::messageAt)).map(MessageStore.MessageEvent::chatId)
            .filter(chat -> chats.stream().anyMatch(c -> c.chatId().equals(chat)))
            .orElse(chats.size() == 1 ? chats.get(0).chatId() : null);
        return new Preview(text(detail.summary()), chats, suggested);
    }

    public CaseService.Detail ask(long id, Integer version, String chatId, String by) {
        CaseService.Summary current = cases.get(id).summary();
        if (version == null || version != current.version()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "O caso está na versão " + current.version() + ". Recarregue antes de perguntar.");
        }
        if (!CaseService.CaseType.PAYMENT.name().equals(current.type())) {
            throw new IllegalArgumentException("Só casos de aprovação de pagamento têm pergunta pelo WhatsApp.");
        }
        if (CaseService.Status.AWAITING_DATA.name().equals(current.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Complete os dados obrigatórios antes de perguntar.");
        }
        String chat = chatId == null ? "" : chatId.trim();
        if (chats().stream().noneMatch(c -> c.chatId().equals(chat))) {
            throw new IllegalArgumentException("Escolha uma conversa autorizada para captura: a resposta só chega ao app por ela.");
        }
        String text = text(current);
        String externalId = send(chat, text);
        long question = jdbc.queryForObject("""
            INSERT INTO case_questions (case_id, version, connector, chat_id, external_id, text, sent_by)
            VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id
            """, Long.class, id, current.version(), CONNECTOR, chat, externalId, text, by);
        // The webhook may have delivered our own message (or even a reply) before the send call returned.
        messages.linkQuestionMessages(null, question);
        jdbc.update("UPDATE cases SET updated_at = %s, updated_by = ? WHERE id = ?".formatted(AuthController.NOW), by, id);
        return cases.get(id);
    }

    private String send(String chat, String text) {
        if (!evolution.configured()) throw unavailable("WhatsApp não configurado (EVOLUTION_API_KEY vazia no .env).");
        String state;
        try {
            state = evolution.state().state();
        } catch (RuntimeException error) {
            log.warn("Evolution API indisponível; pergunta não enviada: {}", error.getMessage());
            throw unavailable("Evolution API indisponível. Tente de novo em instantes.");
        }
        if (!"open".equals(state)) throw unavailable("WhatsApp não conectado (estado: " + state + "). Conecte em Integrações.");
        String id;
        try {
            id = evolution.sendText(chat, text);
        } catch (RuntimeException error) {
            log.error("Falha ao enviar pergunta para {} pelo Evolution API", chat, error);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "O Evolution API recusou o envio: " + error.getMessage());
        }
        if (id == null || id.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "O Evolution API não devolveu o ID da mensagem. Verifique no grupo se ela chegou antes de perguntar de novo.");
        }
        return id;
    }

    /** "*AP-012* · descrição / Favorecido · Destino / Valor / pergunta", as in the flow specification. */
    static String text(CaseService.Summary c) {
        Map<String, String> f = c.fields();
        StringBuilder text = new StringBuilder("*Conta ").append(c.code()).append("* · ").append(f.get("description"))
            .append("\nFavorecido: ").append(f.get("payee"))
            .append("\nDestino: ").append(f.get("destination"))
            .append("\nValor: *R$ ").append(ApproverService.brl(f.get("amount"))).append('*');
        if (f.get("dueDate") != null) text.append("\nVencimento: ").append(String.join("/", reverse(f.get("dueDate").split("-"))));
        return text.append("\n\nPosso registrar o pagamento como autorizado? Responda a esta mensagem (segure e toque em Responder).")
            .toString();
    }

    private static String[] reverse(String[] parts) {
        return new String[] {parts[2], parts[1], parts[0]};
    }

    private List<Chat> chats() {
        return messages.chats().stream().filter(c -> c.active() && CONNECTOR.equals(c.connector()))
            .map(c -> new Chat(c.chatId(), c.name() == null ? c.chatId() : c.name())).toList();
    }

    private static ResponseStatusException unavailable(String reason) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason);
    }
}
