package br.com.intergado.purchases;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Upload of a WhatsApp chat export (ADMIN, like the rest of /api/integrations). dryRun only reads and summarizes. */
@RestController
public class ChatExportController {
    private final ChatExportImporter importer;

    public ChatExportController(ChatExportImporter importer) {
        this.importer = importer;
    }

    @PostMapping(path = "/api/integrations/whatsapp-export", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ChatExportImporter.Summary upload(@RequestParam("file") MultipartFile file,
                                             @RequestParam("chatName") String chatName,
                                             @RequestParam(defaultValue = "AUTO") String dateOrder,
                                             @RequestParam(defaultValue = "America/Sao_Paulo") String zone,
                                             @RequestParam(defaultValue = "false") boolean dryRun,
                                             HttpServletRequest request) throws IOException {
        if (file.isEmpty()) throw new IllegalArgumentException("Envie o .zip ou o .txt exportado pelo WhatsApp.");
        ChatExportParser.DateOrder order;
        ZoneId zoneId;
        try {
            order = ChatExportParser.DateOrder.valueOf(dateOrder.trim().toUpperCase(Locale.ROOT));
            zoneId = ZoneId.of(zone.trim());
        } catch (IllegalArgumentException | DateTimeException error) {
            throw new IllegalArgumentException("Ordem da data ou fuso horário inválido.");
        }
        Path temp = Files.createTempFile("whatsapp-export-", ".upload");
        try {
            file.transferTo(temp);
            return importer.importExport(temp, file.getOriginalFilename(), chatName, order, zoneId, dryRun,
                (String) request.getAttribute(AuthController.EMAIL_ATTRIBUTE));
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> conflict(IllegalStateException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", error.getMessage()));
    }
}
