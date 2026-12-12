package com.bandyakama.chat;

import java.util.List;
import java.util.Map;

/**
 * Le nombre d'éléments d'un résultat d'outil, quelle que soit sa forme : un
 * total annoncé (total, Count, count), une liste, ou un objet qui n'enveloppe
 * qu'une seule liste. null quand la forme ne dit rien d'un nombre (un profil,
 * une fiche). Sert à la mémoire (trace d'un résultat sensible) comme aux vues
 * (pas de bouton vers une liste vide).
 */
public final class ResultSize {
    private ResultSize() {
    }

    public static Long of(Object result) {
        if (result instanceof List<?> list) {
            return (long) list.size();
        }
        if (!(result instanceof Map<?, ?> map)) {
            return null;
        }
        for (String key : List.of("total", "Count", "count")) {
            if (map.get(key) instanceof Number number) {
                return number.longValue();
            }
        }
        List<?> lists = map.values().stream().filter(List.class::isInstance).toList();
        return lists.size() == 1 ? (long) ((List<?>) lists.get(0)).size() : null;
    }
}
