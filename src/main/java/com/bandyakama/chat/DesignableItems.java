package com.bandyakama.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Les éléments désignables d'un résultat sensible, dans leur ordre : ce que
 * la mémoire garde pour que « ces agents », « la deuxième », « leur profil »
 * restent compréhensibles au message suivant. Seuls l'identifiant interne de
 * chaque élément (champ id) et le nom de la liste qui le contient (agents,
 * departs, value…) sont gardés : aucun nom, poste ni autre donnée personnelle.
 * Le modèle retrouve l'élément par son rang, puis rappelle l'outil avec cet
 * identifiant ; SYGPERS reste la source des données.
 */
public final class DesignableItems {
    public static final int MAX_ITEMS = 10;

    private DesignableItems() {
    }

    public static ArrayNode of(Object result, ObjectMapper objectMapper) {
        ArrayNode items = objectMapper.createArrayNode();
        if (result != null) {
            collect(objectMapper.valueToTree(result), "resultat", items, new HashSet<>(), objectMapper);
        }
        return items;
    }

    private static void collect(JsonNode node, String list, ArrayNode items, Set<String> seen,
                                ObjectMapper objectMapper) {
        if (items.size() >= MAX_ITEMS) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                collect(element, list, items, seen, objectMapper);
            }
            return;
        }
        if (!node.isObject()) {
            return;
        }
        JsonNode id = node.get("id");
        // Un même identifiant cité deux fois (un agent dans deux listes) n'est gardé qu'une fois.
        if (id != null && (id.isIntegralNumber() || id.isTextual()) && seen.add(id.asText())) {
            ObjectNode item = objectMapper.createObjectNode();
            item.set("id", id);
            item.put("liste", list);
            items.add(item);
        }
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getValue().isContainerNode()) {
                collect(field.getValue(), field.getKey(), items, seen, objectMapper);
            }
        }
    }
}
