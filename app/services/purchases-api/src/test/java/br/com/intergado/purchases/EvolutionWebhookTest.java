package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.MessageStore.AttachmentKind;
import br.com.intergado.purchases.MessageStore.EventType;
import br.com.intergado.purchases.MessageStore.MessageIn;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Payloads in the shape Evolution 2.3.7 (Baileys) sends; byte fields as {"0":..} objects, as it serializes Uint8Array. */
class EvolutionWebhookTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");
    static final String GROUP = "120363000000000001@g.us";
    static final String OWNER = "5591999990000@s.whatsapp.net";

    static JsonNode json(String text) {
        return JSON.readTree(text.replace('\'', '"'));
    }

    static MessageIn convert(String payload) {
        return EvolutionWebhook.convert(json(payload), NOW).orElseThrow();
    }

    static String envelope(String event, String data) {
        return "{'event':'" + event + "','instance':'intergado','sender':'" + OWNER + "','apikey':'SECRET','date_time':'2026-12-02T09:59:59.000Z','data':" + data + "}";
    }

    @Test
    void groupTextMessage() {
        var in = convert(envelope("messages.upsert", """
            {'key':{'remoteJid':'%s','fromMe':false,'id':'3EB0AAA','participant':'5591988880000@s.whatsapp.net'},
             'pushName':'Heloísa','message':{'conversation':'Boleto da obra, R$ 1.200'},'messageType':'conversation',
             'messageTimestamp':1764669600}""".formatted(GROUP)));
        assertEquals("evolution", in.connector());
        assertEquals(OWNER, in.account());
        assertEquals(GROUP, in.chatId());
        assertEquals("3EB0AAA", in.externalId());
        assertEquals(EventType.NEW, in.eventType());
        assertEquals("5591988880000@s.whatsapp.net", in.sender());
        assertEquals("Heloísa", in.senderName());
        assertEquals("Boleto da obra, R$ 1.200", in.text());
        assertEquals(Instant.ofEpochSecond(1764669600), in.messageAt());
        assertEquals(NOW, in.capturedAt());
        assertTrue(in.attachments().isEmpty());
    }

    @Test
    void phoneNumberIsPreferredOverLidAndOwnMessagesUseTheAccount() {
        var lid = convert(envelope("messages.upsert", """
            {'key':{'remoteJid':'%s','id':'A1','participant':'123456789@lid','participantAlt':'5591977770000@s.whatsapp.net'},
             'message':{'conversation':'ok'},'messageTimestamp':'1764669600'}""".formatted(GROUP)));
        assertEquals("5591977770000@s.whatsapp.net", lid.sender());
        var mine = convert(envelope("messages.upsert", """
            {'key':{'remoteJid':'%s','id':'A2','fromMe':true},'message':{'conversation':'Posso registrar?'},'messageTimestamp':1764669600}"""
            .formatted(GROUP)));
        assertEquals(OWNER, mine.sender());
    }

    @Test
    void documentWithCaptionQuotedAndForwarded() {
        StringBuilder sha = new StringBuilder("{");
        for (int i = 0; i < 32; i++) sha.append(i == 0 ? "" : ",").append("'").append(i).append("':").append(i == 0 ? 255 : i);
        sha.append('}');
        var in = convert(envelope("messages.upsert", """
            {'key':{'remoteJid':'%s','id':'D1','participant':'5591988880000@s.whatsapp.net'},
             'message':{'documentWithCaptionMessage':{'message':{'documentMessage':{'caption':'NF 123','mimetype':'application/pdf',
               'fileName':'nf.pdf','fileLength':{'low':2048,'high':0,'unsigned':true},'fileSha256':%s,
               'contextInfo':{'stanzaId':'Q9','isForwarded':true,'participant':'5591955550000@s.whatsapp.net'}}}}},
             'messageType':'documentMessage','messageTimestamp':1764669600}""".formatted(GROUP, sha)));
        assertEquals("NF 123", in.text());
        assertEquals(1, in.attachments().size());
        var attachment = in.attachments().get(0);
        assertEquals(AttachmentKind.DOCUMENT, attachment.kind());
        assertEquals("application/pdf", attachment.mimeType());
        assertEquals("nf.pdf", attachment.fileName());
        assertEquals(2048L, attachment.sizeBytes());
        assertEquals("D1", attachment.mediaRef());
        assertEquals("ff0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f", attachment.sha256());
        assertEquals("Q9", in.quotedExternalId());
        assertTrue(in.forwarded());
        assertEquals("5591955550000@s.whatsapp.net", in.originalAuthor());
    }

    @Test
    void imageWithoutCaptionHasNoText() {
        var in = convert(envelope("messages.upsert", """
            {'key':{'remoteJid':'%s','id':'I1'},'message':{'imageMessage':{'mimetype':'image/jpeg','fileLength':'5000',
             'fileSha256':'AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=','base64':'Zm9v'}},'messageTimestamp':1764669600}"""
            .formatted(GROUP)));
        assertNull(in.text());
        assertEquals(AttachmentKind.IMAGE, in.attachments().get(0).kind());
        assertEquals(5000L, in.attachments().get(0).sizeBytes());
        assertEquals("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f", in.attachments().get(0).sha256());
        assertFalse(in.rawJson().contains("Zm9v"), "inline base64 is not stored");
    }

    @Test
    void apiKeyIsNeverStored() {
        var in = convert(envelope("messages.upsert", "{'key':{'remoteJid':'" + GROUP + "','id':'K1'},'message':{'conversation':'x'}}"));
        assertFalse(in.rawJson().contains("SECRET"));
        assertTrue(in.rawJson().contains("K1"));
        assertEquals(Instant.parse("2026-12-02T10:00:00Z"), in.messageAt(), "no timestamp: capture time");
    }

    @Test
    void editArrivesAsProtocolMessage() {
        var in = convert(envelope("messages.edited", """
            {'key':{'remoteJid':'%s','id':'3EB0AAA','participant':'5591988880000@s.whatsapp.net'},'type':14,
             'editedMessage':{'conversation':'Boleto da obra, R$ 1.250'},'timestampMs':'1764669700000'}""".formatted(GROUP)));
        assertEquals(EventType.EDIT, in.eventType());
        assertEquals("3EB0AAA", in.externalId());
        assertEquals("Boleto da obra, R$ 1.250", in.text());
        assertEquals("5591988880000@s.whatsapp.net", in.sender());
        assertEquals(Instant.ofEpochMilli(1764669700000L), in.messageAt());
    }

    @Test
    void revokeIsADeletionOfTheOriginalMessage() {
        var in = convert(envelope("MESSAGES_EDITED", """
            {'key':{'remoteJid':'%s','id':'3EB0AAA','fromMe':false,'participant':'5591988880000@s.whatsapp.net'},'type':'REVOKE'}"""
            .formatted(GROUP)));
        assertEquals(EventType.DELETE, in.eventType());
        assertEquals("3EB0AAA", in.externalId());
        assertNull(in.text());
        assertEquals(Instant.parse("2026-12-02T09:59:59Z"), in.messageAt(), "falls back to the webhook date_time");
    }

    @Test
    void eventsWithoutMessageContentAreIgnored() {
        assertTrue(EvolutionWebhook.convert(json(envelope("messages.update",
            "{'keyId':'X','remoteJid':'" + GROUP + "','status':'READ'}")), NOW).isEmpty());
        assertTrue(EvolutionWebhook.convert(json(envelope("connection.update", "{'state':'open'}")), NOW).isEmpty());
        assertTrue(EvolutionWebhook.convert(json(envelope("messages.upsert",
            "{'key':{'remoteJid':'status@broadcast','id':'S'},'message':{'conversation':'story'}}")), NOW).isEmpty());
        assertTrue(EvolutionWebhook.convert(json(envelope("messages.upsert",
            "{'key':{'remoteJid':'" + GROUP + "','id':'R'},'message':{'reactionMessage':{'text':'👍'}}}")), NOW).isEmpty());
        assertTrue(EvolutionWebhook.convert(json(envelope("messages.edited",
            "{'key':{'remoteJid':'" + GROUP + "','id':'E'},'type':3}")), NOW).isEmpty());
    }

    @Test
    void mediaRequestCarriesKeyAndMessage() {
        var request = EvolutionWebhook.mediaRequest(json(envelope("messages.upsert",
            "{'key':{'remoteJid':'" + GROUP + "','id':'I1'},'message':{'imageMessage':{'mimetype':'image/jpeg'}}}")));
        assertEquals("I1", request.path("message").path("key").path("id").asString());
        assertEquals("image/jpeg", request.path("message").path("message").path("imageMessage").path("mimetype").asString());
        assertFalse(request.path("convertToMp4").asBoolean(true));
    }
}
