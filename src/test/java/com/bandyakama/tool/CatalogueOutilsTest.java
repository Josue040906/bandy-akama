package com.bandyakama.tool;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le catalogue scripts/config/tools.json passe les mêmes règles que
 * l'enregistrement d'un outil (PUT /api/tools/{nom}, @Valid) : un texte trop
 * long fait échouer les tests, pas le chargement par configure-assistant.ps1.
 */
class CatalogueOutilsTest {

    @Test
    void lesOutilsReservesAuChefNeSeProposentQuAuChefEtLeRoleEstLuAvecLePrenom() throws Exception {
        JsonNode catalogue = new ObjectMapper().readTree(new File("scripts/config/tools.json"));
        List<String> reservesAuChef = new ArrayList<>();
        List<String> contexte = new ArrayList<>();
        for (JsonNode outil : catalogue) {
            if (outil.path("roles").toString().contains("SPERS_CHEF")) {
                reservesAuChef.add(outil.path("name").asText());
            }
            outil.path("userContextFields").forEach(champ -> contexte.add(champ.asText()));
        }
        assertTrue(reservesAuChef.containsAll(List.of("get_users_activity", "get_user_activities",
                "get_pending_registrations")), reservesAuChef.toString());
        assertTrue(contexte.contains(ToolDefinition.ROLE_CONTEXT_FIELD), contexte.toString());
    }

    @Test
    void chaqueOutilDuCatalogueRespecteLesReglesDEnregistrement() throws Exception {
        ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        JsonNode catalogue = mapper.readTree(new File("scripts/config/tools.json"));
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

        List<String> erreurs = new ArrayList<>();
        for (JsonNode outil : catalogue) {
            ToolDefinition definition = mapper.treeToValue(outil, ToolDefinition.class);
            // configure-assistant.ps1 remplace {RH_API_URL} et {BANDY_API_URL} avant l'enregistrement.
            definition.setUrl(definition.getUrl().replace("{RH_API_URL}", "https://api.test")
                    .replace("{BANDY_API_URL}", "https://bandy.test"));
            try {
                definition.validate();
            } catch (IllegalArgumentException refus) {
                erreurs.add(outil.path("name").asText() + " : " + refus.getMessage());
            }
            Set<ConstraintViolation<ToolDefinition>> violations = validator.validate(definition);
            violations.forEach(violation -> erreurs.add(outil.path("name").asText() + " : "
                    + violation.getPropertyPath() + " " + violation.getMessage()));
        }

        assertTrue(catalogue.size() > 0, "Le catalogue est vide.");
        assertTrue(erreurs.isEmpty(), "Outils refusés à l'enregistrement : " + erreurs);
    }
}
