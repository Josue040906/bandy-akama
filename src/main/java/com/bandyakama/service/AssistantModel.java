package com.bandyakama.service;

import com.bandyakama.chat.ChatResponse;
import com.bandyakama.chat.UserAttachment;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Le modèle qui comprend la demande et choisit les outils : Gemini ou Claude,
 * selon bandy.ai.provider. Le reste de Bandy (catalogue, exécution des outils,
 * confirmations, historique) ne dépend pas du fournisseur.
 */
public interface AssistantModel {

    /**
     * Un tour de conversation. tokenConsumer reçoit le texte au fil de l'eau
     * en streaming ; il est null pour une réponse en une fois. attachment
     * (facultatif) est une photo ou un PDF que le modèle lit avec le message.
     */
    ChatResponse respond(
            String message,
            String authorization,
            String conversationContext,
            UUID requestId,
            Consumer<String> tokenConsumer,
            UserAttachment attachment
    );
}
