package com.bandyakama.service;

import com.bandyakama.tool.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Band'IAkam ne propose à Gemini que les outils permis au rôle de l'utilisateur ;
 * un outil sans rôle se propose à tous, et un rôle inconnu laisse tout proposer
 * (l'API RH reste seule juge des droits).
 */
class OutilsSelonLeRoleTest {

    private static ToolDefinition outil(String nom, String... roles) {
        ToolDefinition outil = new ToolDefinition(nom, "Description", "GET", "https://api.test/" + nom, List.of());
        outil.setWhenToUse("Quand il le faut.");
        outil.setRoles(List.of(roles));
        return outil;
    }

    @Test
    void unOutilSansRoleSeProposeATousEtUnOutilDuChefAuChefSeulement() {
        ToolDefinition commun = outil("search_agents");
        ToolDefinition chef = outil("get_users_activity", "SPERS_CHEF");

        assertTrue(commun.allowsRole("SPERS_AGENT"));
        assertTrue(chef.allowsRole("SPERS_CHEF"));
        assertTrue(chef.allowsRole(" spers_chef "));
        assertFalse(chef.allowsRole("SPERS_AGENT"));
        // Rôle inconnu (contexte indisponible) : rien n'est retiré, l'API juge.
        assertTrue(chef.allowsRole(null));
    }

    @Test
    void seulsLesOutilsPermisAuRoleSontProposes() {
        List<ToolDefinition> outils = List.of(outil("search_agents"), outil("get_users_activity", "SPERS_CHEF"),
                outil("get_pending_registrations", "SPERS_CHEF"));

        assertEquals(List.of("search_agents"), noms(GeminiAssistant.toolsForRole(outils, "SPERS_AGENT")));
        assertEquals(3, GeminiAssistant.toolsForRole(outils, "SPERS_CHEF").size());
        assertEquals(3, GeminiAssistant.toolsForRole(outils, null).size());
    }

    @Test
    void unCodeDeRoleMalFormeEstRefuse() {
        ToolDefinition outil = outil("mauvais", "chef du personnel");

        assertEquals("roles : au plus 10 codes de rôle (par exemple SPERS_CHEF).",
                assertThrows(IllegalArgumentException.class, outil::validate).getMessage());
    }

    private static List<String> noms(List<ToolDefinition> outils) {
        return outils.stream().map(ToolDefinition::getName).toList();
    }
}
