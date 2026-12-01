package com.muqmeen.takaful.service.assistant;

/** The fixed set of things the admin assistant can do. The model may only pick one of these. */
public enum AssistantIntent {
    PENDING_REVIEW,
    AWAITING_PAYMENT,
    NEEDS_INFO,
    NEW_CONSULTATIONS,
    STATS,
    SEARCH,
    SUMMARIZE_APPLICATION,
    DRAFT_MESSAGE,
    PRODUCT_INFO,
    GENERAL;

    public static AssistantIntent parse(String value) {
        if (value == null) {
            return null;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
