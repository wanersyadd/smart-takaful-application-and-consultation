package com.muqmeen.takaful.service.assistant;

import java.util.List;

/**
 * What the admin asked for, as decided by the router.
 *
 * @param lang     "ms" or "en" — the language to answer in
 * @param days     for AWAITING_PAYMENT: only list quotations older than this many days (0 = all)
 * @param period   for STATS: "today", "week" or "month"
 * @param query    for SEARCH: the text to look for
 * @param products for PRODUCT_INFO: product names mentioned (may be empty)
 * @param recordId an application id mentioned explicitly, e.g. "#12" (null when none)
 */
public record AssistantRoute(AssistantIntent intent,
                             String lang,
                             int days,
                             String period,
                             String query,
                             List<String> products,
                             Long recordId) {

    public boolean malay() {
        return "ms".equals(lang);
    }
}
