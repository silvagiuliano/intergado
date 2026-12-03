package br.com.intergado.purchases;

import br.com.intergado.purchases.MessageStore.AttachmentKind;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the text of a WhatsApp chat export ("Exportar conversa"), Android or iPhone, in Portuguese, English or Spanish.
 * Lines without a date header continue the previous message. System lines (group created, member added) are counted
 * and dropped. Dates carry no time zone and no seconds on Android; the caller decides the zone.
 */
final class ChatExportParser {
    enum DateOrder { AUTO, DMY, MDY }

    /** omitted: the export says there was a file but it was exported "sem mídia". */
    record ParsedAttachment(AttachmentKind kind, String fileName, boolean omitted) {}

    record ParsedMessage(int line, LocalDateTime at, String sender, String text, List<ParsedAttachment> attachments) {}

    record Result(List<ParsedMessage> messages, int systemLines, int skippedLines, List<String> skippedSamples, DateOrder order) {}

    /** [02/12/2026, 14:35:12] (iPhone) or 02/12/2026 14:35 - (Android); also 2/12/26, 2:35 PM. */
    private static final Pattern HEADER = Pattern.compile(
        "^\\[?(\\d{1,2})[/.-](\\d{1,2})[/.-](\\d{2,4}),?\\s+(\\d{1,2})[:.](\\d{2})(?:[:.](\\d{2}))?"
            + "(?:\\s*([aApP])\\.?\\s?[mM]\\.?)?(?:\\]\\s?|\\s[-–]\\s)(.*)$");
    private static final Pattern SENDER = Pattern.compile("^(.{1,120}?): (.*)$", Pattern.DOTALL);
    private static final Pattern ANDROID_FILE = Pattern.compile(
        "^(.+\\.[A-Za-z0-9]{1,5}) \\((?:arquivo anexado|file attached|archivo adjunto|ficheiro anexado)\\)$");
    private static final Pattern IPHONE_FILE = Pattern.compile("<(?:anexado|attached|adjunto|anexo): ([^>]+)>");
    private static final Pattern OMITTED = Pattern.compile(
        "^(?:<\\s*(?:m[ií]dia|media|arquivo de m[ií]dia|multimedia)\\s+(?:oculta|ocultada|oculto|omitida|omitido|omitted)\\s*>"
            + "|(imagem|image|imagen|v[ií]deo|[áa]udio|documento|document|figurinha|sticker|gif)\\s+"
            + "(?:ocultad[ao]|omitid[ao]|omitted))$", Pattern.CASE_INSENSITIVE);
    /** Bidirectional marks the exports put around names and system lines. */
    private static final Pattern BIDI = Pattern.compile("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069\\ufeff]");
    private static final int MAX_SAMPLES = 5;

    private static final Map<String, AttachmentKind> OMITTED_KINDS = Map.of("imagem", AttachmentKind.IMAGE,
        "image", AttachmentKind.IMAGE, "imagen", AttachmentKind.IMAGE, "documento", AttachmentKind.DOCUMENT,
        "document", AttachmentKind.DOCUMENT, "figurinha", AttachmentKind.STICKER, "sticker", AttachmentKind.STICKER,
        "gif", AttachmentKind.VIDEO);

    private record Header(int line, int first, int second, int year, int hour, int minute, int secondOfMinute,
                          String ampm, String body, StringBuilder text) {}

    private ChatExportParser() {}

    static Result parse(String content, DateOrder requested) {
        List<Header> headers = new ArrayList<>();
        int skipped = 0;
        List<String> samples = new ArrayList<>();
        String[] lines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].replace(' ', ' ').replace(' ', ' ');
            Matcher m = HEADER.matcher(stripLeadingBidi(line));
            if (m.matches()) {
                headers.add(new Header(i + 1, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                    Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), m.group(6) == null ? 0 : Integer.parseInt(m.group(6)),
                    m.group(7), m.group(8), new StringBuilder()));
            } else if (!headers.isEmpty()) {
                headers.get(headers.size() - 1).text().append('\n').append(line);
            } else if (!BIDI.matcher(line).replaceAll("").isBlank()) {
                skipped++;
                if (samples.size() < MAX_SAMPLES) samples.add("linha " + (i + 1) + ": " + snippet(line));
            }
        }
        DateOrder order = resolveOrder(headers, requested == null ? DateOrder.AUTO : requested);
        List<ParsedMessage> messages = new ArrayList<>();
        int system = 0;
        for (Header h : headers) {
            LocalDateTime at;
            try {
                at = dateTime(h, order);
            } catch (DateTimeException error) {
                skipped++;
                if (samples.size() < MAX_SAMPLES) samples.add("linha " + h.line() + ": data inválida");
                continue;
            }
            Matcher s = SENDER.matcher(h.body());
            if (!s.matches()) {
                system++;
                continue;
            }
            String sender = clean(s.group(1)).replaceFirst("^~\\s*", "").trim();
            String rawText = s.group(2) + h.text();
            List<ParsedAttachment> attachments = new ArrayList<>();
            String text = extractAttachments(clean(rawText), attachments);
            // iPhone marks system lines ("Fulano added you", the encryption notice) with a leading U+200E after the group name.
            if (sender.isEmpty() || attachments.isEmpty() && rawText.startsWith("‎")) {
                system++;
                continue;
            }
            if (text == null && attachments.isEmpty()) continue;
            messages.add(new ParsedMessage(h.line(), at, sender, text, List.copyOf(attachments)));
        }
        return new Result(messages, system, skipped, samples, order);
    }

    /** Removes the file markers from the text, collecting them; returns the remaining text (caption) or null. */
    private static String extractAttachments(String text, List<ParsedAttachment> attachments) {
        String trimmed = text.trim();
        Matcher omitted = OMITTED.matcher(trimmed);
        if (omitted.matches()) {
            String word = omitted.group(1) == null ? "" : omitted.group(1).toLowerCase(Locale.ROOT);
            AttachmentKind kind = word.startsWith("v") ? AttachmentKind.VIDEO : word.startsWith("á") || word.startsWith("a")
                ? AttachmentKind.AUDIO : OMITTED_KINDS.getOrDefault(word, AttachmentKind.OTHER);
            attachments.add(new ParsedAttachment(kind, null, true));
            return null;
        }
        StringBuilder rest = new StringBuilder();
        for (String line : trimmed.split("\n", -1)) {
            Matcher android = ANDROID_FILE.matcher(line.trim());
            if (android.matches()) {
                attachments.add(file(android.group(1).trim()));
                continue;
            }
            Matcher iphone = IPHONE_FILE.matcher(line);
            StringBuilder kept = new StringBuilder();
            while (iphone.find()) {
                attachments.add(file(iphone.group(1).trim()));
                iphone.appendReplacement(kept, "");
            }
            iphone.appendTail(kept);
            if (!rest.isEmpty()) rest.append('\n');
            rest.append(kept);
        }
        String caption = rest.toString().strip();
        return caption.isEmpty() ? null : caption;
    }

    private static ParsedAttachment file(String name) {
        return new ParsedAttachment(kindOf(name), name, false);
    }

    static AttachmentKind kindOf(String fileName) {
        String name = fileName.toUpperCase(Locale.ROOT);
        String ext = extension(fileName);
        if (name.startsWith("STK-") || name.contains("-STICKER-")) return AttachmentKind.STICKER;
        return switch (ext) {
            case "jpg", "jpeg", "png", "gif", "heic", "webp" -> AttachmentKind.IMAGE;
            case "opus", "ogg", "m4a", "mp3", "aac", "amr", "wav" -> AttachmentKind.AUDIO;
            case "mp4", "3gp", "mov", "avi", "mkv" -> AttachmentKind.VIDEO;
            case "pdf", "doc", "docx", "xls", "xlsx", "csv", "txt", "ppt", "pptx", "odt", "ods", "xml", "zip", "rar" -> AttachmentKind.DOCUMENT;
            default -> AttachmentKind.OTHER;
        };
    }

    static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Day first unless a header proves the month comes first (second number above 12), or the caller says so. */
    private static DateOrder resolveOrder(List<Header> headers, DateOrder requested) {
        if (requested != DateOrder.AUTO) return requested;
        boolean firstAbove12 = headers.stream().anyMatch(h -> h.first() > 12);
        boolean secondAbove12 = headers.stream().anyMatch(h -> h.second() > 12);
        if (firstAbove12 && secondAbove12) {
            throw new IllegalArgumentException("As datas do arquivo misturam dia/mês e mês/dia; escolha a ordem da data.");
        }
        return secondAbove12 ? DateOrder.MDY : DateOrder.DMY;
    }

    private static LocalDateTime dateTime(Header h, DateOrder order) {
        int day = order == DateOrder.MDY ? h.second() : h.first();
        int month = order == DateOrder.MDY ? h.first() : h.second();
        int year = h.year() < 100 ? 2000 + h.year() : h.year();
        int hour = h.hour();
        if (h.ampm() != null) {
            if (hour < 1 || hour > 12) throw new DateTimeException("hora fora de 1 a 12");
            boolean pm = h.ampm().equalsIgnoreCase("p");
            hour = hour % 12 + (pm ? 12 : 0);
        }
        return LocalDateTime.of(year, month, day, hour, h.minute(), h.secondOfMinute());
    }

    private static String stripLeadingBidi(String line) {
        int i = 0;
        while (i < line.length() && BIDI.matcher(String.valueOf(line.charAt(i))).matches()) i++;
        return line.substring(i);
    }

    private static String clean(String value) {
        return BIDI.matcher(value).replaceAll("");
    }

    private static String snippet(String line) {
        String value = clean(line).strip();
        return value.length() > 80 ? value.substring(0, 80) + "…" : value;
    }
}
