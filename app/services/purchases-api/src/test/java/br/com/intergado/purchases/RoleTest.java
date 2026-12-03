package br.com.intergado.purchases;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RoleTest {
    @Test
    void readsAreOpenToEveryRole() {
        assertEquals(Role.LEITOR, Role.required("GET", "/api/purchases"));
        assertEquals(Role.LEITOR, Role.required("GET", "/api/farms/3"));
        assertEquals(Role.LEITOR, Role.required("GET", "/api/auth/me"));
        assertEquals(Role.LEITOR, Role.required("POST", "/api/auth/logout"));
    }

    @Test
    void purchaseAndFarmWritesNeedOperator() {
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/purchases"));
        assertEquals(Role.OPERADOR, Role.required("PUT", "/api/purchases/7/status"));
        assertEquals(Role.OPERADOR, Role.required("PUT", "/api/farms/1"));
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/cases"));
        assertEquals(Role.OPERADOR, Role.required("DELETE", "/api/cases/3/messages/9"));
        assertEquals(Role.LEITOR, Role.required("GET", "/api/cases/3"));
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/cases/3/decisions"));
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/cases/3/reviews"));
        assertEquals(Role.OPERADOR, Role.required("GET", "/api/approvers"));
        assertEquals(Role.ADMIN, Role.required("POST", "/api/approvers"));
        assertEquals(Role.ADMIN, Role.required("PUT", "/api/approvers/2"));
        assertEquals(Role.OPERADOR, Role.required("GET", "/api/cases/7/ask"), "lists the authorized chats");
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/cases/7/ask"));
        assertEquals(Role.LEITOR, Role.required("GET", "/api/cases/7"));
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/cases/7/execution"));
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/cases/7/flags/review"));
    }

    @Test
    void usersAndIntegrationsAreAdminOnlyEvenForReads() {
        assertEquals(Role.ADMIN, Role.required("GET", "/api/users"));
        assertEquals(Role.ADMIN, Role.required("PUT", "/api/users/a@b.com"));
        assertEquals(Role.ADMIN, Role.required("GET", "/api/integrations"));
        assertEquals(Role.ADMIN, Role.required("POST", "/api/integrations/evolution/test"));
    }

    @Test
    void unknownWritesDefaultToAdminAndPrefixesDoNotLeak() {
        assertEquals(Role.ADMIN, Role.required("DELETE", "/api/something-new"));
        assertEquals(Role.ADMIN, Role.required("POST", "/api/purchasesX"));
        assertEquals(Role.LEITOR, Role.required("GET", "/api/users-export"), "starts with /api/users but is not under it");
    }

    @Test
    void hierarchyAndParsing() {
        assertTrue(Role.ADMIN.includes(Role.OPERADOR));
        assertTrue(Role.OPERADOR.includes(Role.LEITOR));
        assertFalse(Role.LEITOR.includes(Role.OPERADOR));
        assertEquals(Role.OPERADOR, Role.parse(" operador "));
        assertThrows(IllegalArgumentException.class, () -> Role.parse("ROOT"));
    }

    @Test
    void storedMessagesNeedOperatorEvenForReads() {
        assertEquals(Role.OPERADOR, Role.required("GET", "/api/messages"));
        assertEquals(Role.OPERADOR, Role.required("GET", "/api/messages/3"));
        assertEquals(Role.ADMIN, Role.required("POST", "/api/integrations/ingest-chats"));
        assertEquals(Role.OPERADOR, Role.required("GET", "/api/messages/attachments/5/file"));
        assertEquals(Role.OPERADOR, Role.required("POST", "/api/messages/attachments/5/retry"));
        assertEquals(Role.ADMIN, Role.required("POST", "/api/integrations/evolution/webhook"));
        assertEquals(Role.ADMIN, Role.required("POST", "/api/integrations/whatsapp-export"));
    }
}
