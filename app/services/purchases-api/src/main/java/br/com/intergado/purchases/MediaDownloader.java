package br.com.intergado.purchases;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Downloads the attachments of stored messages into the media volume.
 * A failed download is not lost: it stays PENDING with a later retry, and after the last automatic attempt it is
 * FAILED with the reason, until an operator asks again (POST /api/messages/attachments/{id}/retry).
 */
@Service
public class MediaDownloader {
    private static final Logger log = LoggerFactory.getLogger(MediaDownloader.class);
    /** Wait before attempts 2, 3, 4 and 5; after the 5th failure the attachment is FAILED. */
    static final List<Duration> BACKOFF = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2));
    private static final int BATCH = 10;
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyy/MM").withZone(ZoneOffset.UTC);
    private static final Map<String, String> EXTENSIONS = Map.ofEntries(
        Map.entry("application/pdf", ".pdf"), Map.entry("image/jpeg", ".jpg"), Map.entry("image/png", ".png"),
        Map.entry("image/webp", ".webp"), Map.entry("audio/ogg", ".ogg"), Map.entry("audio/mpeg", ".mp3"),
        Map.entry("audio/mp4", ".m4a"), Map.entry("video/mp4", ".mp4"), Map.entry("text/plain", ".txt"),
        Map.entry("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".xlsx"),
        Map.entry("application/vnd.openxmlformats-officedocument.wordprocessingml.document", ".docx"));

    /** Downloads one attachment from the connector; tests replace it. */
    interface Source {
        EvolutionClient.Media download(MessageStore.PendingMedia media) throws Exception;
    }

    private final MessageStore store;
    private final Source source;
    private final Path root;
    private final long maxBytes;
    private final Clock clock;
    private final boolean enabled;

    @Autowired
    public MediaDownloader(MessageStore store, EvolutionClient evolution, JsonMapper json,
                           @Value("${app.media.dir}") String dir, @Value("${app.media.max-bytes}") long maxBytes) {
        this(store, media -> evolution.downloadMedia(EvolutionWebhook.mediaRequest(json.readTree(media.rawJson()))),
            Path.of(dir), maxBytes, Clock.systemUTC(), evolution.configured());
    }

    MediaDownloader(MessageStore store, Source source, Path root, long maxBytes, Clock clock, boolean enabled) {
        this.store = store;
        this.source = source;
        this.root = root.toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "${app.media.poll:PT20S}")
    public void scheduled() {
        if (enabled) run();
    }

    /** Processes one batch of due downloads; returns how many were attempted. */
    int run() {
        List<MessageStore.PendingMedia> due = store.dueMedia(EvolutionWebhook.CONNECTOR, clock.instant(), BATCH);
        for (MessageStore.PendingMedia media : due) download(media);
        return due.size();
    }

    private void download(MessageStore.PendingMedia media) {
        if (media.declaredSize() != null && media.declaredSize() > maxBytes) {
            fail(media, "Arquivo de " + media.declaredSize() + " bytes acima do limite de " + maxBytes + " (MEDIA_MAX_BYTES)", true);
            return;
        }
        EvolutionClient.Media file;
        try {
            file = source.download(media);
        } catch (RestClientResponseException error) {
            fail(media, "Conector respondeu " + error.getStatusCode().value() + ": " + error.getResponseBodyAsString(), false);
            return;
        } catch (Exception error) {
            fail(media, "Conector: " + error.getMessage(), false);
            return;
        }
        if (file.bytes().length > maxBytes) {
            fail(media, "Arquivo de " + file.bytes().length + " bytes acima do limite de " + maxBytes + " (MEDIA_MAX_BYTES)", true);
            return;
        }
        String sha256 = sha256(file.bytes());
        if (media.declaredSha256() != null && !media.declaredSha256().equalsIgnoreCase(sha256)) {
            // The connector delivered something else than the message announced: do not keep it as evidence.
            fail(media, "sha256 do arquivo baixado (" + sha256 + ") difere do informado na mensagem", true);
            return;
        }
        String mime = media.mimeType() != null ? media.mimeType() : file.mimeType();
        String relative;
        try {
            relative = write(media.id(), file.bytes(), extension(mime));
        } catch (IOException error) {
            fail(media, "Não foi possível gravar no volume de mídia: " + error.getMessage(), false);
            return;
        }
        store.mediaStored(media.id(), relative, sha256, file.bytes().length, mime);
        log.info("Anexo {} baixado: {} bytes em {}", media.id(), file.bytes().length, relative);
    }

    long maxBytes() {
        return maxBytes;
    }

    /** Writes the file of one attachment into the volume (yyyy/MM/{id}{extension}) and returns the relative path. */
    String write(long attachmentId, byte[] bytes, String extension) throws IOException {
        String relative = MONTH.format(clock.instant()) + "/" + attachmentId + extension;
        Path target = root.resolve(relative).normalize();
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "download-", ".part");
        try {
            Files.write(temp, bytes);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
        return relative;
    }

    private void fail(MessageStore.PendingMedia media, String reason, boolean permanent) {
        int attempt = media.attempts() + 1;
        Instant next = permanent || attempt > BACKOFF.size() ? null : clock.instant().plus(BACKOFF.get(attempt - 1));
        store.mediaFailed(media.id(), reason, next);
        log.warn("Anexo {}: tentativa {} falhou ({}){}", media.id(), attempt, reason,
            next == null ? "; marcado como FAILED" : "; nova tentativa em " + next);
    }

    /** Resolves a stored relative path inside the media volume, refusing anything that escapes it. */
    Path resolve(String storagePath) {
        Path path = root.resolve(storagePath).normalize();
        if (!path.startsWith(root)) throw new IllegalArgumentException("Caminho fora do volume de mídia");
        return path;
    }

    static String extension(String mime) {
        if (mime == null) return "";
        return EXTENSIONS.getOrDefault(mime.split(";")[0].trim().toLowerCase(), "");
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
