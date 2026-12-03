package br.com.intergado.purchases;

import br.com.intergado.purchases.MessageStore.AttachmentIn;
import br.com.intergado.purchases.MessageStore.AttachmentKind;
import br.com.intergado.purchases.MessageStore.EventType;
import br.com.intergado.purchases.MessageStore.MessageIn;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Converts an Evolution API v2 webhook into the connector-neutral MessageIn.
 *
 * Checked against Evolution 2.3.7 (Baileys): new messages come as "messages.upsert" with data = { key, pushName,
 * message, contextInfo, messageType, messageTimestamp }; edits and deletions come only as "messages.edited" with
 * data = the protocolMessage { key (of the original message), type, editedMessage, timestampMs }.
 * Byte fields (fileSha256, mediaKey) arrive as objects with numeric keys.
 */
final class EvolutionWebhook {
    static final String CONNECTOR = "evolution";
    /** Wrappers that Evolution unwraps before downloading media; the content is under .message. */
    private static final List<String> WRAPPERS = List.of("ephemeralMessage", "documentWithCaptionMessage", "viewOnceMessage",
        "viewOnceMessageV2", "viewOnceMessageV2Extension", "editedMessage");
    private static final Map<String, AttachmentKind> MEDIA = Map.of(
        "imageMessage", AttachmentKind.IMAGE, "documentMessage", AttachmentKind.DOCUMENT, "audioMessage", AttachmentKind.AUDIO,
        "videoMessage", AttachmentKind.VIDEO, "ptvMessage", AttachmentKind.VIDEO, "stickerMessage", AttachmentKind.STICKER);
    /** protocolMessage.type: REVOKE = 0, MESSAGE_EDIT = 14 (numbers in Baileys objects, names if serialized by proto JSON). */
    private static final int REVOKE = 0;
    private static final int MESSAGE_EDIT = 14;

    private EvolutionWebhook() {}

    /** Empty when the event carries no message to keep (status updates, presence, other events, status@broadcast). */
    static Optional<MessageIn> convert(JsonNode payload, Instant now) {
        String event = text(payload, "event");
        JsonNode data = payload.path("data");
        if (event == null || !data.isObject()) return Optional.empty();
        String normalized = event.toLowerCase().replace('_', '.');
        String account = Optional.ofNullable(text(payload, "sender")).orElse(text(payload, "instance"));
        if (account == null) return Optional.empty();
        String raw = sanitized(payload).toString();
        return switch (normalized) {
            case "messages.upsert" -> upsert(account, data, now, raw);
            case "messages.edited" -> protocol(account, data, payload, now, raw);
            default -> Optional.empty();
        };
    }

    private static Optional<MessageIn> upsert(String account, JsonNode data, Instant now, String raw) {
        JsonNode key = data.path("key");
        String chat = text(key, "remoteJid");
        String id = text(key, "id");
        if (chat == null || id == null || chat.equals("status@broadcast")) return Optional.empty();
        JsonNode message = unwrap(data.path("message"));
        // A protocolMessage inside upsert is handled by messages.edited; reactions and receipts are not content.
        if (message.has("protocolMessage") || message.has("reactionMessage") || message.has("senderKeyDistributionMessage") && message.size() == 1) {
            return Optional.empty();
        }
        boolean fromMe = key.path("fromMe").asBoolean(false);
        String sender = fromMe ? account : firstNonBlank(text(key, "participantAlt"), text(key, "participant"), text(key, "senderPn"), chat);
        JsonNode context = context(data, message);
        boolean forwarded = context.path("isForwarded").asBoolean(false) || context.path("forwardingScore").asInt(0) > 0;
        Instant at = seconds(data.path("messageTimestamp")).orElse(now);

        List<AttachmentIn> attachments = new ArrayList<>();
        String caption = null;
        for (Map.Entry<String, AttachmentKind> media : MEDIA.entrySet()) {
            JsonNode content = message.path(media.getKey());
            if (!content.isObject()) continue;
            caption = text(content, "caption");
            attachments.add(new AttachmentIn(media.getValue(), text(content, "mimetype"), text(content, "fileName"),
                size(content.path("fileLength")), id, hex(content.path("fileSha256"))));
        }
        String body = firstNonBlank(text(message, "conversation"), text(message.path("extendedTextMessage"), "text"), caption);
        if (body == null && attachments.isEmpty()) {
            // Contacts, locations, polls: kept with the raw content so nothing sent to an authorized chat is lost.
            body = "[" + Optional.ofNullable(text(data, "messageType")).orElse("mensagem sem texto") + "]";
        }
        return Optional.of(new MessageIn(CONNECTOR, account, chat, id, null, EventType.NEW, sender, text(data, "pushName"),
            forwarded ? text(context, "participant") : null, forwarded, text(context, "stanzaId"), at, now, body, attachments, raw));
    }

    private static Optional<MessageIn> protocol(String account, JsonNode data, JsonNode payload, Instant now, String raw) {
        JsonNode key = data.path("key");
        String chat = text(key, "remoteJid");
        String id = text(key, "id");
        if (chat == null || id == null || chat.equals("status@broadcast")) return Optional.empty();
        EventType type;
        JsonNode typeNode = data.path("type");
        if (typeNode.isNumber() ? typeNode.asInt() == REVOKE : "REVOKE".equals(text(data, "type"))) type = EventType.DELETE;
        else if (typeNode.isNumber() ? typeNode.asInt() == MESSAGE_EDIT : "MESSAGE_EDIT".equals(text(data, "type"))) type = EventType.EDIT;
        else return Optional.empty();
        String text = null;
        if (type == EventType.EDIT) {
            JsonNode edited = unwrap(data.path("editedMessage"));
            text = firstNonBlank(text(edited, "conversation"), text(edited.path("extendedTextMessage"), "text"),
                text(edited.path("imageMessage"), "caption"), text(edited.path("videoMessage"), "caption"),
                text(edited.path("documentMessage"), "caption"));
        }
        boolean fromMe = key.path("fromMe").asBoolean(false);
        // The protocolMessage does not say who edited; the key points at the original author (only they can edit).
        String sender = fromMe ? account : firstNonBlank(text(key, "participantAlt"), text(key, "participant"), chat);
        Instant at = millis(data.path("timestampMs")).or(() -> dateTime(text(payload, "date_time"))).orElse(now);
        return Optional.of(new MessageIn(CONNECTOR, account, chat, id, null, type, sender, null, null, false, null,
            at, now, text, List.of(), raw));
    }

    /** The message part Evolution needs to download an attachment again: { key, message }. */
    static ObjectNode mediaRequest(JsonNode payload) {
        JsonNode data = payload.path("data");
        ObjectNode message = JsonNodeFactory.instance.objectNode();
        message.set("key", data.path("key"));
        message.set("message", data.path("message"));
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        request.set("message", message);
        request.put("convertToMp4", false);
        return request;
    }

    private static JsonNode unwrap(JsonNode message) {
        JsonNode current = message;
        for (int depth = 0; depth < 4; depth++) {
            JsonNode inner = null;
            for (String wrapper : WRAPPERS) {
                if (current.path(wrapper).path("message").isObject()) inner = current.path(wrapper).path("message");
            }
            if (inner == null) return current;
            current = inner;
        }
        return current;
    }

    private static JsonNode context(JsonNode data, JsonNode message) {
        if (data.path("contextInfo").isObject()) return data.path("contextInfo");
        for (JsonNode content : message) {
            if (content.path("contextInfo").isObject()) return content.path("contextInfo");
        }
        return JsonNodeFactory.instance.objectNode();
    }

    /** Removes the API key (sent when Evolution exposes it) and inline media base64 before storing the raw payload. */
    static JsonNode sanitized(JsonNode payload) {
        JsonNode copy = payload.deepCopy();
        if (copy instanceof ObjectNode root) {
            root.remove("apikey");
            if (root.path("data").path("message") instanceof ObjectNode message) {
                // Evolution puts it at message.base64 when the webhook has base64 on; also drop it inside each content.
                message.remove("base64");
                for (JsonNode content : message) if (content instanceof ObjectNode node) node.remove("base64");
            }
        }
        return copy;
    }

    /** WhatsApp hashes come as base64 text or as {"0":12,"1":34,...}; both become lowercase hex. */
    static String hex(JsonNode node) {
        byte[] bytes = null;
        if (node.isString()) {
            try {
                bytes = Base64.getDecoder().decode(node.asString());
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        } else if (node.isObject() && node.size() > 0) {
            bytes = new byte[node.size()];
            for (int i = 0; i < bytes.length; i++) {
                JsonNode value = node.path(String.valueOf(i));
                if (!value.isNumber()) return null;
                bytes[i] = (byte) value.asInt();
            }
        }
        return bytes != null && bytes.length == 32 ? HexFormat.of().formatHex(bytes) : null;
    }

    private static Long size(JsonNode node) {
        if (node.isNumber()) return node.asLong() >= 0 ? node.asLong() : null;
        if (node.isString()) {
            try {
                long value = Long.parseLong(node.asString());
                return value >= 0 ? value : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        // Long from protobufjs: { low, high, unsigned }
        if (node.has("low")) return (node.path("high").asLong() << 32) | (node.path("low").asLong() & 0xffffffffL);
        return null;
    }

    private static Optional<Instant> seconds(JsonNode node) {
        Long value = size(node);
        return value == null || value == 0 ? Optional.empty() : Optional.of(Instant.ofEpochSecond(value));
    }

    private static Optional<Instant> millis(JsonNode node) {
        Long value = size(node);
        return value == null || value == 0 ? Optional.empty() : Optional.of(Instant.ofEpochMilli(value));
    }

    private static Optional<Instant> dateTime(String value) {
        if (value == null) return Optional.empty();
        try {
            return Optional.of(Instant.parse(value));
        } catch (DateTimeParseException ignored) {
            return Optional.empty();
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull() || value.isContainer()) return null;
        String text = value.asString();
        return text == null || text.isBlank() ? null : text;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return null;
    }
}
