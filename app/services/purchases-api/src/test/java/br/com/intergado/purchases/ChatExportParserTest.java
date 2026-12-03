package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import br.com.intergado.purchases.ChatExportParser.DateOrder;
import br.com.intergado.purchases.MessageStore.AttachmentKind;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class ChatExportParserTest {
    @Test
    void readsAndroidExportInPortuguese() {
        String text = """
            02/12/2026 08:10 - As mensagens e ligações são protegidas com a criptografia de ponta a ponta.
            02/12/2026 08:11 - Ana criou o grupo "Pagamentos"
            02/12/2026 08:15 - Ana: Boleto da ração, vence sexta
            segunda linha do pedido
            02/12/2026 08:16 - Ana: BOLETO-123.pdf (arquivo anexado)
            Boleto Agropecuária Silva
            02/12/2026 08:20 - +55 65 99999-0000: <Mídia oculta>
            13/12/2026 21:05 - Bruno: ok: pode pagar
            """;
        var result = ChatExportParser.parse(text, DateOrder.AUTO);

        assertEquals(DateOrder.DMY, result.order());
        assertEquals(2, result.systemLines());
        assertEquals(4, result.messages().size());
        var first = result.messages().get(0);
        assertEquals("Ana", first.sender());
        assertEquals("Boleto da ração, vence sexta\nsegunda linha do pedido", first.text());
        assertEquals(LocalDateTime.of(2026, 12, 2, 8, 15), first.at());
        assertEquals(3, first.line());

        var file = result.messages().get(1);
        assertEquals("Boleto Agropecuária Silva", file.text());
        assertEquals(1, file.attachments().size());
        assertEquals("BOLETO-123.pdf", file.attachments().get(0).fileName());
        assertEquals(AttachmentKind.DOCUMENT, file.attachments().get(0).kind());

        var omitted = result.messages().get(2);
        assertEquals("+55 65 99999-0000", omitted.sender());
        assertNull(omitted.text());
        assertTrue(omitted.attachments().get(0).omitted());

        // Only the first ": " separates the author from the text.
        assertEquals("ok: pode pagar", result.messages().get(3).text());
    }

    @Test
    void readsIphoneExportWithBidiMarksAndSeconds() {
        String text = "﻿[02/12/2026, 14:35:12] Pagamentos: ‎As mensagens e ligações são protegidas\n"
            + "[02/12/2026, 14:35:40] Pagamentos: ‎Ana adicionou você\n"
            + "‎[02/12/2026, 14:36:01] ~ Ana Souza: ‎<anexado: 00000012-PHOTO-2026-12-02-14-36-01.jpg>\n"
            + "[02/12/2026, 14:37:00] Bruno: ‎imagem ocultada\n"
            + "[02/12/2026, 14:38:30] Bruno: Aprovado\n";
        var result = ChatExportParser.parse(text, DateOrder.AUTO);

        assertEquals(2, result.systemLines());
        assertEquals(3, result.messages().size());
        var photo = result.messages().get(0);
        assertEquals("Ana Souza", photo.sender());
        assertNull(photo.text());
        assertEquals("00000012-PHOTO-2026-12-02-14-36-01.jpg", photo.attachments().get(0).fileName());
        assertEquals(AttachmentKind.IMAGE, photo.attachments().get(0).kind());
        assertEquals(LocalDateTime.of(2026, 12, 2, 14, 36, 1), photo.at());
        assertEquals(AttachmentKind.IMAGE, result.messages().get(1).attachments().get(0).kind());
        assertTrue(result.messages().get(1).attachments().get(0).omitted());
        assertEquals("Aprovado", result.messages().get(2).text());
    }

    @Test
    void detectsMonthFirstAndTwelveHourClock() {
        String text = """
            12/2/26, 2:35 PM - Ana: invoice attached
            12/13/26, 12:05 AM - Bob: IMG-20261213-WA0001.jpg (file attached)
            """;
        var result = ChatExportParser.parse(text, DateOrder.AUTO);
        assertEquals(DateOrder.MDY, result.order());
        assertEquals(LocalDateTime.of(2026, 12, 2, 14, 35), result.messages().get(0).at());
        assertEquals(LocalDateTime.of(2026, 12, 13, 0, 5), result.messages().get(1).at());
        assertEquals(AttachmentKind.IMAGE, result.messages().get(1).attachments().get(0).kind());
    }

    @Test
    void ambiguousDatesFollowTheChosenOrder() {
        String text = "03/04/2026 10:00 - Ana: oi\n";
        assertEquals(LocalDateTime.of(2026, 4, 3, 10, 0), ChatExportParser.parse(text, DateOrder.AUTO).messages().get(0).at());
        assertEquals(LocalDateTime.of(2026, 3, 4, 10, 0), ChatExportParser.parse(text, DateOrder.MDY).messages().get(0).at());
    }

    @Test
    void mixedDateOrdersAreRefused() {
        String text = "13/01/2026 10:00 - Ana: oi\n01/13/2026 10:00 - Ana: oi\n";
        assertThrows(IllegalArgumentException.class, () -> ChatExportParser.parse(text, DateOrder.AUTO));
    }

    @Test
    void countsLinesBeforeTheFirstMessage() {
        var result = ChatExportParser.parse("lixo no começo\n\n02/12/2026 08:15 - Ana: oi\n", DateOrder.AUTO);
        assertEquals(1, result.skippedLines());
        assertTrue(result.skippedSamples().get(0).contains("lixo no começo"));
        assertFalse(result.messages().isEmpty());
    }

    @Test
    void stickersAndAudioByFileName() {
        assertEquals(AttachmentKind.STICKER, ChatExportParser.kindOf("STK-20261202-WA0003.webp"));
        assertEquals(AttachmentKind.AUDIO, ChatExportParser.kindOf("PTT-20261202-WA0004.opus"));
        assertEquals(AttachmentKind.OTHER, ChatExportParser.kindOf("contato.vcf"));
    }
}
