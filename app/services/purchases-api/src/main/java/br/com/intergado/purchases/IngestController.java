package br.com.intergado.purchases;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/**
 * Message entry for the connectors (/api/ingest, token from INGEST_TOKEN, outside the session filter),
 * the stored messages (/api/messages) and the chats whose capture is authorized (/api/integrations/ingest-chats).
 */
@RestController
public class IngestController {
    private static final Logger log = LoggerFactory.getLogger(IngestController.class);
    static final int MIN_TOKEN_LENGTH = 24;
    private static final int MAX_RAW_CHARS = 256 * 1024;
    private static final String CONNECTOR = "[a-z0-9_-]{1,40}";

    private final MessageStore store;
    private final MediaDownloader media;
    private final byte[] token;

    public IngestController(MessageStore store, MediaDownloader media, @Value("${app.ingest.token:}") String token) {
        this.store = store;
        this.media = media;
        String trimmed = token == null ? "" : token.trim();
        if (!trimmed.isEmpty() && trimmed.length() < MIN_TOKEN_LENGTH) {
            log.error("INGEST_TOKEN tem menos de {} caracteres; a entrada de mensagens fica desativada.", MIN_TOKEN_LENGTH);
            trimmed = "";
        }
        this.token = trimmed.getBytes(StandardCharsets.UTF_8);
    }

    public record AttachmentInput(
        MessageStore.AttachmentKind kind,
        @Size(max = 120) String mimeType,
        @Size(max = 255) String fileName,
        @Min(0) Long sizeBytes,
        @Size(max = 2000) String mediaRef,
        @Pattern(regexp = "[0-9a-fA-F]{64}") String sha256
    ) {}

    public record MessageInput(
        @NotNull @Pattern(regexp = CONNECTOR) String connector,
        @NotBlank @Size(max = 100) String account,
        @NotBlank @Size(max = 200) String chatId,
        @NotBlank @Size(max = 200) String externalId,
        @Size(max = 200) String eventId,
        MessageStore.EventType eventType,
        @NotBlank @Size(max = 200) String sender,
        @Size(max = 200) String senderName,
        @Size(max = 200) String originalAuthor,
        Boolean forwarded,
        @Size(max = 200) String quotedExternalId,
        @NotNull Instant messageAt,
        Instant capturedAt,
        @Size(max = 65535) String text,
        @Size(max = 20) List<@Valid @NotNull AttachmentInput> attachments,
        JsonNode raw
    ) {}

    public record ChatInput(
        @NotNull @Pattern(regexp = CONNECTOR) String connector,
        @NotBlank @Size(max = 200) String chatId,
        @Size(max = 120) String name,
        Boolean active
    ) {}

    @PostMapping("/api/ingest/messages")
    public ResponseEntity<MessageStore.Result> ingest(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                                                      @Valid @RequestBody MessageInput input) {
        requireToken(authorization);
        String raw = input.raw() == null || input.raw().isNull() ? null : input.raw().toString();
        if (raw != null && raw.length() > MAX_RAW_CHARS) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Conteúdo bruto acima de 256 KB");
        }
        var attachments = input.attachments() == null ? List.<MessageStore.AttachmentIn>of() : input.attachments().stream()
            .map(a -> new MessageStore.AttachmentIn(a.kind(), a.mimeType(), a.fileName(), a.sizeBytes(), a.mediaRef(),
                a.sha256() == null ? null : a.sha256().toLowerCase()))
            .toList();
        var result = store.ingest(new MessageStore.MessageIn(input.connector(), input.account().trim(), input.chatId().trim(),
            input.externalId().trim(), input.eventId(), input.eventType(), input.sender().trim(), input.senderName(),
            input.originalAuthor(), Boolean.TRUE.equals(input.forwarded()), input.quotedExternalId(), input.messageAt(),
            input.capturedAt(), input.text(), attachments, raw));
        HttpStatus status = switch (result.outcome()) {
            case STORED -> HttpStatus.CREATED;
            case DUPLICATE -> HttpStatus.OK;
            // Accepted and dropped on purpose: the connector may move on, nothing from this chat is kept.
            case IGNORED_CHAT -> HttpStatus.ACCEPTED;
        };
        return ResponseEntity.status(status).body(result);
    }

    /** Evolution API webhook (messages.upsert, messages.edited). Events without a message are acknowledged and dropped. */
    @PostMapping("/api/ingest/evolution/webhook")
    public ResponseEntity<Map<String, Object>> evolution(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                                                         @RequestBody JsonNode payload) {
        requireToken(authorization);
        var message = EvolutionWebhook.convert(payload, Instant.now());
        if (message.isEmpty()) return ResponseEntity.ok(Map.of("outcome", "IGNORED_EVENT"));
        if (message.get().rawJson().length() > MAX_RAW_CHARS) {
            log.warn("Webhook do Evolution acima de 256 KB descartado (conversa {}, mensagem {})", message.get().chatId(), message.get().externalId());
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Conteúdo bruto acima de 256 KB");
        }
        var result = store.ingest(message.get());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", result.id());
        body.put("outcome", result.outcome());
        return ResponseEntity.status(result.outcome() == MessageStore.Outcome.STORED ? HttpStatus.CREATED : HttpStatus.OK).body(body);
    }

    @GetMapping("/api/messages/attachments/{id}/file")
    public ResponseEntity<Resource> attachmentFile(@PathVariable long id) {
        var file = store.mediaFile(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Anexo não baixado"));
        Path path = media.resolve(file.storagePath());
        if (!Files.isRegularFile(path)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Arquivo ausente no volume de mídia");
        MediaType type;
        try {
            type = file.mimeType() == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(file.mimeType());
        } catch (InvalidMediaTypeException error) {
            type = MediaType.APPLICATION_OCTET_STREAM;
        }
        String name = file.fileName() != null ? file.fileName() : "anexo-" + id + MediaDownloader.extension(file.mimeType());
        // attachment, never inline: files come from outside and must not run as a page of this site.
        return ResponseEntity.ok().contentType(type)
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
            .header("X-Content-Type-Options", "nosniff")
            .body(new FileSystemResource(path));
    }

    @PostMapping("/api/messages/attachments/{id}/retry")
    public Map<String, Object> retryAttachment(@PathVariable long id) {
        if (!store.retryMedia(id)) throw new ResponseStatusException(HttpStatus.CONFLICT, "Só anexos com falha voltam para a fila");
        return Map.of("id", id, "status", "PENDING");
    }

    @GetMapping("/api/messages")
    public List<MessageStore.MessageEvent> messages(@RequestParam(required = false) String chatId,
                                                    @RequestParam(defaultValue = "false") boolean unlinked,
                                                    @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit) {
        return store.list(chatId, unlinked, limit);
    }

    @GetMapping("/api/integrations/ingest-chats")
    public List<MessageStore.Chat> chats() {
        return store.chats();
    }

    @PostMapping("/api/integrations/ingest-chats")
    public MessageStore.Chat saveChat(@Valid @RequestBody ChatInput input, HttpServletRequest request) {
        return store.saveChat(input.connector(), input.chatId().trim(), input.name(), !Boolean.FALSE.equals(input.active()),
            (String) request.getAttribute(AuthController.EMAIL_ATTRIBUTE));
    }

    private void requireToken(String authorization) {
        if (token.length == 0) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Entrada de mensagens desativada (INGEST_TOKEN vazio)");
        String informed = authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7).trim() : "";
        if (!MessageDigest.isEqual(token, informed.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Token do conector inválido");
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> statusError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode())
            .body(Map.of("error", error.getReason() == null ? "Não foi possível concluir a operação." : error.getReason()));
    }
}
