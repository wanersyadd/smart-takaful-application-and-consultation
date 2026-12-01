package com.muqmeen.takaful.service.assistant;

import java.io.Serializable;
import java.util.List;

/**
 * One assistant answer as the admin UI renders it: a plain-text message, optional record links
 * (built by the server, never by the model), an optional editable message draft and follow-up
 * suggestions. {@code source} says whether Gemini helped ("ai") or only the built-in rules ran.
 */
public record AssistantReply(String text,
                             List<Item> items,
                             Draft draft,
                             List<String> suggestions,
                             String source) implements Serializable {

    public static AssistantReply rules(String text, List<Item> items, List<String> suggestions) {
        return new AssistantReply(text, items, null, suggestions, "rules");
    }

    public AssistantReply withSource(String newSource) {
        return new AssistantReply(text, items, draft, suggestions, newSource);
    }

    /** A link to a record in the admin area. */
    public record Item(String title, String subtitle, String href, String badge, String badgeClass) implements Serializable {
    }

    /**
     * A message the admin can edit and send themselves. The phone/email come from the record and
     * go only to the admin's browser — they are never part of a Gemini prompt.
     */
    public record Draft(String text, String recipientName, String phone, String email, String channel) implements Serializable {
    }
}
