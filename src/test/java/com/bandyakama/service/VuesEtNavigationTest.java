package com.bandyakama.service;

import com.bandyakama.chat.ChatResponse;
import com.bandyakama.chat.ResultSize;
import com.bandyakama.executor.ToolExecutor;
import com.bandyakama.observability.PerformanceTelemetry;
import com.bandyakama.tool.ToolActionLevel;
import com.bandyakama.tool.ToolDefinition;
import com.bandyakama.tool.ToolDestinationPolicy;
import com.bandyakama.tool.ToolParameter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.google.genai.types.Tool;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les mécanismes généraux qui évitent à l'utilisateur de guider Band'IAkam pas
 * à pas : la vue d'une consultation (la page qui montre le même résultat),
 * l'argument « ouvrir » de tout outil qui ouvre une page, et le rangement des
 * actions d'un tour. Aucun test ne dépend d'une phrase ni d'un outil métier
 * particulier : les outils sont fabriqués pour l'occasion.
 */
class VuesEtNavigationTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<Map<String, Object>> appels = new ArrayList<>();
    private Object reponseApi = Map.of("value", List.of(Map.of("id", 7), Map.of("id", 9)), "Count", 2);
    private RuntimeException refusApi;

    private final ToolExecutor executor = new ToolExecutor(
            RestClient.builder(), new ToolDestinationPolicy(List.of("https://api.test"))) {
        @Override
        public Object execute(ToolDefinition tool, Map<String, Object> arguments, String authorization,
                              String idempotencyKey) {
            // Comme le vrai exécuteur : un argument non déclaré est refusé avant toute requête.
            if (!tool.getParameters().stream().map(ToolParameter::getName).toList().containsAll(arguments.keySet())) {
                throw new IllegalArgumentException("Un argument non déclaré a été fourni.");
            }
            appels.add(arguments);
            if (refusApi != null) {
                throw refusApi;
            }
            return reponseApi;
        }
    };
    private final AssistantTools tools = new AssistantTools(executor, new PerformanceTelemetry(), objectMapper);

    // --- Catalogue : ce qu'une vue peut déclarer.

    @Test
    void uneConsultationDeclareUneVueQuiReprendSesParametres() {
        ToolDefinition liste = liste();
        liste.validate();
        assertTrue(liste.opensPage());
    }

    @Test
    void uneVueNeVisePasUneAutreOrigineNiUnParametreInconnu() {
        for (String vue : List.of("https://ailleurs.test/x", "//ailleurs.test", "/a/../b",
                "/elements?etat={inconnu}", "/elements/{etat}")) {
            ToolDefinition liste = liste();
            liste.setView(vue);
            assertThrows(IllegalArgumentException.class, liste::validate, vue);
        }
    }

    @Test
    void seuleUneConsultationDeclareUneVueEtOuvrirEstReserve() {
        ToolDefinition navigation = navigation();
        navigation.setView("/elements");
        assertThrows(IllegalArgumentException.class, navigation::validate);

        ToolDefinition reserve = liste();
        reserve.setParameters(List.of(parametre(ToolDefinition.OPEN_ARGUMENT, "boolean", false)));
        reserve.setView("/elements");
        assertThrows(IllegalArgumentException.class, reserve::validate);
    }

    // --- Construction de la route.

    @Test
    void laRouteDeLaVueOmetLesFiltresAbsentsEtEncodeLesValeurs() {
        ChatResponse.Action vue = executor.viewAction(liste(), Map.of("etat", "EN_COURS", "personne", "Hery & Co"));
        assertEquals("VIEW", vue.type());
        assertEquals("/elements?etat=EN_COURS&qui=Hery%20%26%20Co", vue.route());

        assertEquals("/elements", executor.viewAction(liste(), Map.of()).route());
        assertEquals("/elements?etat=2", executor.viewAction(liste(), Map.of("etat", 2.0)).route());
    }

    // --- Exécution d'un appel.

    @Test
    void uneConsultationReussieEmporteSaVueProposee() {
        AssistantTools.Execution execution = executer(liste(), Map.of("etat", "EN_COURS"));

        assertEquals("/elements?etat=EN_COURS", execution.view().route());
        assertFalse(execution.view().ouvrir());
        assertNull(execution.action());
        assertTrue(String.valueOf(execution.forModel().get("vue")).contains("bouton"));
    }

    @Test
    void ouvrirEstRetireAvantLAppelEtOuvreLaVue() {
        AssistantTools.Execution execution = executer(liste(), Map.of("etat", "EN_COURS", "ouvrir", true));

        assertEquals(List.of(Map.of("etat", "EN_COURS")), appels, "l'API ne reçoit jamais « ouvrir »");
        assertEquals(Map.of("etat", "EN_COURS"), execution.arguments());
        assertTrue(execution.view().ouvrir());
        assertTrue(String.valueOf(execution.forModel().get("vue")).contains("s’ouvre"));
    }

    @Test
    void uneNavigationDemandeeSOuvreEtUneSimpleNavigationResteProposee() {
        AssistantTools.Execution ouverte = executer(navigation(), Map.of("element", 9, "ouvrir", true));
        AssistantTools.Execution proposee = executer(navigation(), Map.of("element", 9));

        assertEquals("/elements?element=9", ouverte.action().route());
        assertTrue(ouverte.action().ouvrir());
        assertFalse(proposee.action().ouvrir());
        assertTrue(appels.isEmpty(), "une navigation n'appelle jamais l'API");
    }

    @Test
    void unOutilSansPageNAcceptePasOuvrir() {
        ToolDefinition sansVue = liste();
        sansVue.setView(null);
        AssistantTools.Execution execution = executer(sansVue, Map.of("ouvrir", true));

        assertTrue(execution.refused(), "argument non déclaré : refusé comme avant");
        assertTrue(appels.isEmpty());
    }

    @Test
    void unRefusDeLApiNePorteAucuneVue() {
        refusApi = HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", new org.springframework.http.HttpHeaders(),
                "{\"message\":\"Accès réservé\"}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        AssistantTools.Execution execution = executer(liste(), Map.of("etat", "EN_COURS", "ouvrir", true));

        assertTrue(execution.refused());
        assertNull(execution.view());
        AssistantTools.TurnOutcome tour = new AssistantTools.TurnOutcome();
        tour.record("lister_elements", Map.of(), execution);
        assertTrue(tour.actions.isEmpty(), "rien n'est ouvert après un refus");
    }

    @Test
    void unResultatVideNeProposePasDePageVideSaufSiLUtilisateurLaDemande() {
        reponseApi = Map.of("value", List.of(), "Count", 0);
        assertNull(executer(liste(), Map.of("etat", "EN_COURS")).view());
        assertTrue(executer(liste(), Map.of("etat", "EN_COURS", "ouvrir", true)).view().ouvrir());
    }

    @Test
    void unResultatSansNombreGardeSaVue() {
        reponseApi = Map.of("nom", "Rabe");
        assertEquals("/elements", executer(liste(), Map.of()).view().route());
    }

    // --- Rangement d'un tour.

    @Test
    void unTourEnchaineConsultationPuisNavigationSansDoublonEtOuvreLaPage() {
        AssistantTools.TurnOutcome tour = new AssistantTools.TurnOutcome();
        tour.record("lister_elements", Map.of(), executer(liste(), Map.of("etat", "EN_COURS")));
        tour.record("ouvrir_liste", Map.of(), executer(navigationListe(), Map.of("etat", "EN_COURS", "ouvrir", true)));

        assertEquals(1, tour.actions.size());
        assertEquals("/elements?etat=EN_COURS", tour.actions.get(0).route());
        assertTrue(tour.actions.get(0).ouvrir());
        assertEquals(1, tour.executed.size(), "le résultat de la consultation reste affiché");
        assertEquals(Map.of("etat", "EN_COURS"), tour.states.get(0).arguments());
    }

    @Test
    void unFormulaireNEstJamaisFusionneAvecUnePageDeMemeRoute() {
        AssistantTools.TurnOutcome tour = new AssistantTools.TurnOutcome();
        ChatResponse.Action formulaire = new ChatResponse.Action("PREPARE", "preparer", "/elements",
                Map.of("champ", "valeur"));
        tour.record("preparer", Map.of(), new AssistantTools.Execution(Map.of(), false, false, formulaire));
        tour.record("lister_elements", Map.of(), executer(liste(), Map.of("ouvrir", true)));

        assertEquals(2, tour.actions.size());
        assertEquals("PREPARE", tour.actions.get(0).type());
    }

    @Test
    void unTourSansTexteRenvoieQuandMemeUneReponse() {
        AssistantTools.TurnOutcome tour = new AssistantTools.TurnOutcome();

        assertEquals(AssistantTools.NO_RELIABLE_ANSWER, tour.response("").message());
        assertEquals(AssistantTools.NO_RELIABLE_ANSWER, tour.response("  ").message());
        assertEquals(AssistantTools.NO_RELIABLE_ANSWER, tour.response(null).message());
        assertEquals("Voici le profil.", tour.response("Voici le profil.").message());
    }

    // --- Ce que Gemini voit.

    @Test
    void geminiRecoitOuvrirSeulementSurLesOutilsQuiOuvrentUnePage() {
        ToolDefinition sansVue = liste();
        sansVue.setName("compter_elements");
        sansVue.setView(null);
        Tool tool = GeminiAssistant.toGeminiTool(List.of(liste(), navigation(), sansVue));

        Map<String, Schema> proprietes = new LinkedHashMap<>();
        for (FunctionDeclaration declaration : tool.functionDeclarations().orElseThrow()) {
            Schema schema = declaration.parameters().orElseThrow();
            proprietes.put(declaration.name().orElseThrow(),
                    schema.properties().orElse(Map.of()).get(ToolDefinition.OPEN_ARGUMENT));
        }
        assertTrue(proprietes.get("lister_elements") != null);
        assertTrue(proprietes.get("ouvrir_element") != null);
        assertNull(proprietes.get("compter_elements"));
    }

    @Test
    void laMemoireGardeLeNombreDElementsQuelleQueSoitLaFormeDuResultat() {
        assertEquals(2L, ResultSize.of(Map.of("value", List.of(1, 2), "Count", 2)));
        assertEquals(3L, ResultSize.of(List.of(1, 2, 3)));
        assertEquals(5L, ResultSize.of(Map.of("total", 5, "agents", List.of())));
        assertEquals(1L, ResultSize.of(Map.of("elements", List.of(1))));
        assertNull(ResultSize.of(Map.of("a", List.of(), "b", List.of())));
    }

    // --- Outils fabriqués pour les tests.

    private AssistantTools.Execution executer(ToolDefinition outil, Map<String, Object> arguments) {
        return tools.execute(outil.getName(), arguments, null, UUID.randomUUID(), Map.of(outil.getName(), outil),
                new ToolInvocationCache(objectMapper), () -> { });
    }

    private static ToolDefinition liste() {
        ToolDefinition outil = new ToolDefinition("lister_elements", "Liste des éléments.", "GET",
                "https://api.test/elements", new ArrayList<>(List.of(
                        parametre("etat", "string", false), parametre("personne", "string", false))));
        outil.setWhenToUse("Pour lister des éléments.");
        outil.setView("/elements?etat={etat}&qui={personne}");
        return outil;
    }

    private static ToolDefinition navigation() {
        ToolDefinition outil = new ToolDefinition("ouvrir_element", "Ouvre un élément.", "GET", "/elements",
                List.of(parametre("element", "integer", true)));
        outil.setWhenToUse("Pour ouvrir un élément.");
        outil.setActionLevel(ToolActionLevel.NAVIGATE);
        return outil;
    }

    private static ToolDefinition navigationListe() {
        ToolDefinition outil = new ToolDefinition("ouvrir_liste", "Ouvre la liste.", "GET", "/elements",
                List.of(parametre("etat", "string", false)));
        outil.setWhenToUse("Pour ouvrir la liste.");
        outil.setActionLevel(ToolActionLevel.NAVIGATE);
        return outil;
    }

    private static ToolParameter parametre(String nom, String type, boolean obligatoire) {
        ToolParameter parametre = new ToolParameter(nom, type, "Paramètre " + nom, obligatoire);
        parametre.setLocation("query");
        return parametre;
    }
}
