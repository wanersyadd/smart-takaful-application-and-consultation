package com.muqmeen.takaful.service.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muqmeen.takaful.service.chat.GeminiClient;
import com.muqmeen.takaful.service.chat.GeminiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns an admin's question into an {@link AssistantRoute}. Gemini only classifies the question
 * into one of the fixed intents — it never sees customer records. When Gemini is unavailable (or
 * answers with something invalid) the keyword rules below take over, so data questions keep
 * working on the free tier's bad days.
 */
@Component
public class AssistantRouter {

    private static final Logger log = LoggerFactory.getLogger(AssistantRouter.class);

    private static final String ROUTER_PROMPT = """
            You route questions typed by a staff member in the admin area of a Malaysian Takaful
            agency system (Muqmeen Group). Pick exactly ONE intent:
            - PENDING_REVIEW: applications waiting for review / to approve / submitted.
            - AWAITING_PAYMENT: quoted but unpaid applications, outstanding payments.
            - NEEDS_INFO: applications waiting for customer corrections / missing info.
            - NEW_CONSULTATIONS: consultation requests, leads, enquiries, who to call back.
            - STATS: counts and figures for a period (today, this week, this month), performance.
            - SEARCH: find a specific customer / application / consultation by name, email or product.
            - SUMMARIZE_APPLICATION: summarise or check an application, what is missing, is it ready to quote.
            - DRAFT_MESSAGE: write/draft a WhatsApp or email message to a customer.
            - PRODUCT_INFO: questions about Takaful products/plans, comparing plans, eligibility, coverage.
            - GENERAL: how to use the admin system, Takaful concepts, greetings, anything else.
            Answer with JSON only:
            {"intent":"...","lang":"ms|en","days":0,"period":"today|week|month","query":"","products":[],"recordId":null}
            lang = the language the staff member wrote in (Malay -> "ms", English -> "en").
            days = minimum age in days if they mention one (e.g. "lebih 7 hari" -> 7), else 0.
            period = only for STATS; default "month".
            query = only for SEARCH: the name/email/product text to search for.
            products = product names mentioned, if any.
            recordId = an application number if they mention one like "#12" or "permohonan 12", else null.""";

    private static final Pattern MALAY_WORDS = Pattern.compile(
            "(?i)\\b(berapa|siapa|senarai|permohonan|bayar|bayaran|belum|minggu|bulan|hari|ringkas|ringkaskan|draf|mesej|tolong|"
                    + "apa|yang|untuk|dengan|pelanggan|produk|pelan|beza|bandingkan|ini|ni|tu|ke|ada|tak|tidak|boleh|saya|aku|"
                    + "semak|cari|konsultasi|perlu|kurang|sudah|dah|bagi|buat|tulis|kenapa|bagaimana|macam)\\b");
    private static final Pattern DAYS = Pattern.compile("(\\d{1,3})\\s*(hari|day|days)", Pattern.CASE_INSENSITIVE);
    private static final Pattern RECORD_ID = Pattern.compile("(?:#|\\b(?:permohonan|application|app|id)\\s*#?)\\s*(\\d{1,9})\\b", Pattern.CASE_INSENSITIVE);

    private final GeminiClient geminiClient;
    private final ObjectMapper objectMapper;

    public AssistantRouter(GeminiClient geminiClient, ObjectMapper objectMapper) {
        this.geminiClient = geminiClient;
        this.objectMapper = objectMapper;
    }

    /**
     * @param message      the admin's question
     * @param previousAsks the admin's own earlier questions (for follow-ups like "and last week?")
     * @param contextType  the kind of page the admin is on ("application", "consultation", ...) or null
     */
    public Routed route(String message, List<String> previousAsks, String contextType) {
        AssistantRoute byRules = byRules(message, contextType);
        // Clear questions are answered straight away; the model is only asked when the rules
        // can't tell what the admin wants (that keeps data answers instant on the free tier).
        if (byRules.intent() != AssistantIntent.GENERAL || !geminiClient.isConfigured()) {
            return new Routed(byRules, false);
        }
        try {
            StringBuilder prompt = new StringBuilder();
            if (contextType != null) {
                prompt.append("The staff member is currently viewing a ").append(contextType).append(" page.\n");
            }
            if (previousAsks != null && !previousAsks.isEmpty()) {
                prompt.append("Their previous questions, oldest first:\n");
                previousAsks.forEach(q -> prompt.append("- ").append(q).append('\n'));
            }
            prompt.append("Question to route: ").append(message);
            AssistantRoute byModel = parse(geminiClient.generateJsonQuick(ROUTER_PROMPT, prompt.toString()), byRules);
            return new Routed(byModel != null ? byModel : byRules, byModel != null);
        } catch (GeminiException e) {
            log.warn("Assistant router: Gemini unavailable, using rules. cause={}", e.getMessage());
            return new Routed(byRules, false);
        }
    }

    private AssistantRoute parse(String raw, AssistantRoute fallback) {
        try {
            JsonNode root = objectMapper.readTree(stripFences(raw));
            AssistantIntent intent = AssistantIntent.parse(root.path("intent").asText(null));
            if (intent == null) {
                return null;
            }
            String lang = "en".equalsIgnoreCase(root.path("lang").asText()) ? "en"
                    : "ms".equalsIgnoreCase(root.path("lang").asText()) ? "ms" : fallback.lang();
            int days = Math.max(0, Math.min(365, root.path("days").asInt(0)));
            String period = switch (root.path("period").asText("month").toLowerCase(Locale.ROOT)) {
                case "today" -> "today";
                case "week" -> "week";
                default -> "month";
            };
            String query = clip(root.path("query").asText(""), 80);
            List<String> products = new ArrayList<>();
            root.path("products").forEach(p -> {
                if (products.size() < 4 && p.isTextual() && !p.asText().isBlank()) {
                    products.add(clip(p.asText(), 80));
                }
            });
            Long recordId = root.path("recordId").canConvertToLong() && root.path("recordId").asLong() > 0
                    ? root.path("recordId").asLong() : fallback.recordId();
            if (intent == AssistantIntent.SEARCH && query.isBlank()) {
                query = fallback.query();
            }
            return new AssistantRoute(intent, lang, days == 0 ? fallback.days() : days, period, query, products, recordId);
        } catch (Exception e) {
            log.warn("Assistant router: could not parse Gemini answer, using rules. cause={}", e.getMessage());
            return null;
        }
    }

    /** Keyword routing used whenever Gemini cannot help. Order matters: most specific first. */
    AssistantRoute byRules(String message, String contextType) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        String lang = detectLanguage(message);
        int days = 0;
        Matcher dm = DAYS.matcher(m);
        if (dm.find()) {
            days = Integer.parseInt(dm.group(1));
        }
        Long recordId = null;
        Matcher rm = RECORD_ID.matcher(m);
        if (rm.find()) {
            recordId = Long.parseLong(rm.group(1));
        }
        String period = has(m, "hari ini", "today", "harini") ? "today"
                : has(m, "minggu", "week") ? "week" : "month";

        AssistantIntent intent;
        if (has(m, "draf", "draft", "mesej", "message", "whatsapp", "email kepada", "emel kepada", "tulis emel", "tulis mesej", "write an email", "write a message", "write to")) {
            intent = AssistantIntent.DRAFT_MESSAGE;
        } else if (!has(m, "konsultasi", "consultation") && has(m, "ringkas", "summar", "apa yang kurang", "what's missing", "what is missing", "sedia untuk quot", "ready to quote", "semak permohonan ini", "check this")) {
            intent = AssistantIntent.SUMMARIZE_APPLICATION;
        } else if (has(m, "belum bayar", "tertunggak", "unpaid", "awaiting payment", "pending payment", "belum dibayar", "outstanding", "bayaran tertangguh")) {
            intent = AssistantIntent.AWAITING_PAYMENT;
        } else if (has(m, "needs info", "pembetulan", "correction", "kurang maklumat", "missing info")) {
            intent = AssistantIntent.NEEDS_INFO;
        } else if (has(m, "konsultasi", "consultation", "enquir", "inquir", "lead", "call back", "hubungi semula")) {
            intent = AssistantIntent.NEW_CONSULTATIONS;
        } else if (has(m, "menunggu semakan", "perlu disemak", "to review", "waiting for review", "pending review", "belum disemak", "nak semak", "need review")) {
            intent = AssistantIntent.PENDING_REVIEW;
        } else if (has(m, "harga", "premium", "caruman", "price", "cost", "kelayakan", "eligib", "manfaat", "benefit", "coverage", "perlindungan", "beza", "compare", "banding")) {
            intent = AssistantIntent.PRODUCT_INFO;
        } else if (has(m, "statistik", "stats", "statistic", "prestasi", "performance", "jualan", "sales")
                || (has(m, "berapa", "how many", "how much", "jumlah", "total")
                && has(m, "permohonan", "application", "bayaran", "payment", "konsultasi", "consultation", "pelanggan", "customer", "kutipan", "collected", "plan finder"))) {
            intent = AssistantIntent.STATS;
        } else if (has(m, "cari ", "search", "find ", "mana permohonan", "where is")) {
            intent = AssistantIntent.SEARCH;
        } else if (has(m, "produk", "product", "pelan", "plan ", "plans", "takaful")) {
            intent = AssistantIntent.PRODUCT_INFO;
        } else {
            intent = AssistantIntent.GENERAL;
        }
        String query = intent == AssistantIntent.SEARCH ? searchTerm(m) : "";
        return new AssistantRoute(intent, lang, days, period, query, List.of(), recordId);
    }

    static String detectLanguage(String message) {
        if (message == null) {
            return "en";
        }
        Matcher matcher = MALAY_WORDS.matcher(message);
        int hits = 0;
        while (matcher.find()) {
            hits++;
        }
        return hits > 0 ? "ms" : "en";
    }

    private static String searchTerm(String m) {
        String term = m.replaceAll("(?i)\\b(tolong|please|cari|search( for)?|find|mana|permohonan|application|pelanggan|customer|untuk|for|bernama|named)\\b", " ")
                .replaceAll("[?!.,]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return clip(term, 80);
    }

    private static boolean has(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        String v = value.trim();
        return v.length() > max ? v.substring(0, max) : v;
    }

    private static String stripFences(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.startsWith("```")) {
            s = s.replaceFirst("^```(?:json)?", "");
            int end = s.lastIndexOf("```");
            if (end >= 0) {
                s = s.substring(0, end);
            }
        }
        return s.trim();
    }

    /** The route plus whether Gemini produced it (false = keyword rules). */
    public record Routed(AssistantRoute route, boolean byModel) {
    }
}
