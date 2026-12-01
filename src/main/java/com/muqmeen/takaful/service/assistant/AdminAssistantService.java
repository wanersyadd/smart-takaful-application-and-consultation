package com.muqmeen.takaful.service.assistant;

import com.muqmeen.takaful.domain.ApplicationStatus;
import com.muqmeen.takaful.service.assistant.AssistantDataService.AppRow;
import com.muqmeen.takaful.service.assistant.AssistantDataService.ApplicationFacts;
import com.muqmeen.takaful.service.assistant.AssistantDataService.Check;
import com.muqmeen.takaful.service.assistant.AssistantDataService.ConsultRow;
import com.muqmeen.takaful.service.assistant.AssistantDataService.ConsultationFacts;
import com.muqmeen.takaful.service.assistant.AssistantDataService.PlanFinderSnapshot;
import com.muqmeen.takaful.service.assistant.AssistantDataService.ProductFacts;
import com.muqmeen.takaful.service.assistant.AssistantDataService.SearchResult;
import com.muqmeen.takaful.service.assistant.AssistantDataService.Stats;
import com.muqmeen.takaful.service.assistant.AssistantReply.Draft;
import com.muqmeen.takaful.service.assistant.AssistantReply.Item;
import com.muqmeen.takaful.service.chat.GeminiClient;
import com.muqmeen.takaful.service.chat.GeminiContent;
import com.muqmeen.takaful.service.chat.GeminiException;
import com.muqmeen.takaful.service.chat.GeminiPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The admin "copilot". Read-only by design: it lists, summarises and drafts, but every action
 * (status changes, quotations, sending messages) stays with the admin.
 *
 * <p>Privacy rule (PDPA, Gemini free tier may use prompts to improve Google's models): customer
 * records never go to Gemini in full. Data questions are answered by the server from the
 * database; summaries send only anonymised facts (product, status, checklist, income band, coarse
 * Plan Finder answers); drafts send only the customer's first name. As a last guard every prompt
 * is scrubbed of the record's full name, email and phone before it leaves the server.
 */
@Service
public class AdminAssistantService {

    private static final Logger log = LoggerFactory.getLogger(AdminAssistantService.class);
    private static final int LIST_LIMIT = 8;
    private static final int OVERDUE_DAYS = 2;
    private static final Pattern MARKDOWN = Pattern.compile("\\*\\*|__|^#+\\s*", Pattern.MULTILINE);
    private static final Pattern BULLET = Pattern.compile("^\\s*[*-]\\s+", Pattern.MULTILINE);

    private static final String STYLE_RULES = """
            Reply in plain text only: no markdown, no asterisks, no headings. You may use short lines
            starting with "• " for lists. Never invent premiums, policy figures, contract terms or
            customer details that are not given to you.""";

    private final AssistantRouter router;
    private final AssistantDataService data;
    private final GeminiClient geminiClient;

    public AdminAssistantService(AssistantRouter router, AssistantDataService data, GeminiClient geminiClient) {
        this.router = router;
        this.data = data;
        this.geminiClient = geminiClient;
    }

    /**
     * @param message      the admin's question
     * @param previousAsks the admin's earlier questions in this session (oldest first)
     * @param context      the page the admin is on (may be {@link Context#NONE})
     * @param action       a quick-action shortcut ("summarize", "draft") that skips routing, or null
     */
    public AssistantReply reply(String message, List<String> previousAsks, Context context, String action) {
        Context ctx = context == null ? Context.NONE : context;
        AssistantRoute route;
        boolean routedByModel = false;
        AssistantIntent forced = "summarize".equals(action) ? AssistantIntent.SUMMARIZE_APPLICATION
                : "draft".equals(action) ? AssistantIntent.DRAFT_MESSAGE : null;
        if (forced != null) {
            AssistantRoute rules = router.byRules(message, ctx.type());
            route = new AssistantRoute(forced, rules.lang(), 0, "month", "", List.of(), null);
        } else {
            AssistantRouter.Routed routed = router.route(message, previousAsks, ctx.type());
            route = routed.route();
            routedByModel = routed.byModel();
        }

        AssistantReply reply = switch (route.intent()) {
            case PENDING_REVIEW -> pendingReview(route);
            case AWAITING_PAYMENT -> awaitingPayment(route);
            case NEEDS_INFO -> needsInfo(route);
            case NEW_CONSULTATIONS -> consultations(route);
            case STATS -> stats(route);
            case SEARCH -> search(route);
            case SUMMARIZE_APPLICATION -> summarize(route, ctx);
            case DRAFT_MESSAGE -> draft(route, ctx, message, previousAsks);
            case PRODUCT_INFO -> products(route, message, ctx);
            case GENERAL -> general(route, message, previousAsks);
        };
        return routedByModel && "rules".equals(reply.source()) ? reply.withSource("ai-routed") : reply;
    }

    // ================================================================ data questions (server only)

    private AssistantReply pendingReview(AssistantRoute r) {
        List<AppRow> rows = data.pendingReview();
        boolean ms = r.malay();
        if (rows.isEmpty()) {
            return AssistantReply.rules(ms ? "Tiada permohonan yang menunggu semakan sekarang. Semua sudah dikemas kini."
                    : "No applications are waiting for review right now. You're all caught up.", List.of(),
                    ms ? List.of("Siapa belum bayar?", "Konsultasi baru") : List.of("Who hasn't paid yet?", "New consultations"));
        }
        LocalDateTime overdueBefore = LocalDateTime.now().minusDays(OVERDUE_DAYS);
        long overdue = rows.stream().filter(a -> a.receivedAt().isBefore(overdueBefore)).count();
        String text = ms
                ? rows.size() + " permohonan menunggu semakan" + (overdue > 0 ? ", " + overdue + " daripadanya sudah lebih " + OVERDUE_DAYS + " hari." : ".")
                + " Disusun dari yang paling lama menunggu."
                : rows.size() + (rows.size() == 1 ? " application is" : " applications are") + " waiting for review"
                + (overdue > 0 ? ", " + overdue + " of them for more than " + OVERDUE_DAYS + " days." : ".")
                + " Oldest first.";
        return AssistantReply.rules(text + more(rows.size(), ms), appItems(rows, ms, false),
                ms ? List.of("Permohonan menunggu pembetulan", "Statistik bulan ini") : List.of("Applications waiting on corrections", "Stats this month"));
    }

    private AssistantReply awaitingPayment(AssistantRoute r) {
        List<AppRow> rows = data.awaitingPayment(r.days());
        boolean ms = r.malay();
        String scope = r.days() > 0 ? (ms ? " lebih " + r.days() + " hari" : " for more than " + r.days() + " days") : "";
        if (rows.isEmpty()) {
            return AssistantReply.rules(ms ? "Tiada quotation yang belum dibayar" + scope + "."
                    : "No unpaid quotations" + scope + ".", List.of(), List.of());
        }
        BigDecimal total = rows.stream().map(AppRow::quoteTotal).filter(t -> t != null).reduce(BigDecimal.ZERO, BigDecimal::add);
        String text = ms
                ? rows.size() + " pelanggan sudah menerima quotation tetapi belum bayar" + scope + ", berjumlah " + rm(total) + ". Disusun dari quotation paling lama."
                : rows.size() + (rows.size() == 1 ? " customer has" : " customers have") + " an unpaid quotation" + scope + ", totalling " + rm(total) + ". Oldest quotation first.";
        return AssistantReply.rules(text + more(rows.size(), ms), appItems(rows, ms, true),
                ms ? List.of("Belum bayar lebih 7 hari") : List.of("Unpaid for more than 7 days"));
    }

    private AssistantReply needsInfo(AssistantRoute r) {
        List<AppRow> rows = data.needsInfo();
        boolean ms = r.malay();
        if (rows.isEmpty()) {
            return AssistantReply.rules(ms ? "Tiada permohonan yang menunggu pembetulan daripada pelanggan."
                    : "No applications are waiting on customer corrections.", List.of(), List.of());
        }
        String text = ms ? rows.size() + " permohonan menunggu pelanggan membuat pembetulan."
                : rows.size() + (rows.size() == 1 ? " application is" : " applications are") + " waiting on customer corrections.";
        return AssistantReply.rules(text + more(rows.size(), ms), appItems(rows, ms, false), List.of());
    }

    private AssistantReply consultations(AssistantRoute r) {
        List<ConsultRow> rows = data.openConsultations();
        boolean ms = r.malay();
        if (rows.isEmpty()) {
            return AssistantReply.rules(ms ? "Tiada permintaan konsultasi yang masih terbuka." : "There are no open consultation requests.",
                    List.of(), List.of());
        }
        long fresh = rows.stream().filter(c -> "NEW".equals(c.status())).count();
        String text = ms
                ? rows.size() + " konsultasi masih terbuka, " + fresh + " daripadanya baru dan belum dihubungi. Terbaru di atas."
                : rows.size() + " open consultation " + (rows.size() == 1 ? "request" : "requests") + ", " + fresh + " new and not yet contacted. Newest first.";
        List<Item> items = rows.stream().limit(LIST_LIMIT).map(c -> new Item(c.name(),
                join(c.about(), c.preferredContact(), ago(c.createdAt(), ms)),
                "/admin/consultations/" + c.id(), c.status(), "status-" + c.status().toLowerCase(Locale.ROOT))).toList();
        return AssistantReply.rules(text + more(rows.size(), ms), items,
                ms ? List.of("Statistik minggu ini") : List.of("Stats this week"));
    }

    private AssistantReply stats(AssistantRoute r) {
        Stats s = data.stats(r.period());
        boolean ms = r.malay();
        String label = switch (r.period()) {
            case "today" -> ms ? "Hari ini" : "Today";
            case "week" -> ms ? "7 hari lepas" : "Last 7 days";
            default -> ms ? "Bulan ini" : "This month";
        };
        String text = ms ? label + ":\n"
                + "• Permohonan diterima: " + s.applicationsReceived() + "\n"
                + "• Bayaran diterima: " + rm(s.paidAmount()) + "\n"
                + "• Permintaan konsultasi: " + s.consultations() + "\n"
                + "• Plan Finder digunakan: " + s.planFinderUses() + "\n"
                + "Status semasa: " + s.toReview() + " menunggu semakan, " + s.needsInfo() + " menunggu pembetulan, "
                + s.awaitingPayment() + " menunggu bayaran."
                : label + ":\n"
                + "• Applications received: " + s.applicationsReceived() + "\n"
                + "• Payments received: " + rm(s.paidAmount()) + "\n"
                + "• Consultation requests: " + s.consultations() + "\n"
                + "• Plan Finder uses: " + s.planFinderUses() + "\n"
                + "Right now: " + s.toReview() + " to review, " + s.needsInfo() + " waiting on corrections, "
                + s.awaitingPayment() + " awaiting payment.";
        List<String> next = switch (r.period()) {
            case "today" -> ms ? List.of("Statistik minggu ini", "Statistik bulan ini") : List.of("Stats this week", "Stats this month");
            case "week" -> ms ? List.of("Statistik hari ini", "Statistik bulan ini") : List.of("Stats today", "Stats this month");
            default -> ms ? List.of("Statistik hari ini", "Statistik minggu ini") : List.of("Stats today", "Stats this week");
        };
        return AssistantReply.rules(text, List.of(), next);
    }

    private AssistantReply search(AssistantRoute r) {
        boolean ms = r.malay();
        if (r.query() == null || r.query().isBlank() || r.query().length() < 2) {
            return AssistantReply.rules(ms ? "Nak cari apa? Taip nama, emel atau nama produk, contohnya \"cari Aisyah\"."
                    : "What should I look for? Type a name, email or product, e.g. \"find Aisyah\".", List.of(), List.of());
        }
        SearchResult result = data.search(r.query());
        List<Item> items = new ArrayList<>(appItems(result.applications(), ms, false));
        result.consultations().forEach(c -> items.add(new Item(c.name(),
                (ms ? "Konsultasi · " : "Consultation · ") + join(c.about(), ago(c.createdAt(), ms)),
                "/admin/consultations/" + c.id(), c.status(), "status-" + c.status().toLowerCase(Locale.ROOT))));
        String text = items.isEmpty()
                ? (ms ? "Tiada rekod yang sepadan dengan \"" + r.query() + "\"." : "Nothing matches \"" + r.query() + "\".")
                : (ms ? "Jumpa " + items.size() + " rekod untuk \"" + r.query() + "\"." : "Found " + items.size() + " records for \"" + r.query() + "\".");
        return AssistantReply.rules(text, items, List.of());
    }

    // ================================================================ application summary

    private AssistantReply summarize(AssistantRoute r, Context ctx) {
        boolean ms = r.malay();
        Long id = r.recordId() != null ? r.recordId() : ("application".equals(ctx.type()) ? ctx.id() : null);
        Optional<ApplicationFacts> found = data.applicationFacts(id);
        if (found.isEmpty()) {
            return AssistantReply.rules(ms
                            ? "Buka halaman permohonan dahulu (atau sebut nombornya, contohnya \"ringkaskan permohonan #12\"), kemudian saya boleh ringkaskan."
                            : "Open an application first (or mention its number, e.g. \"summarise application #12\") and I'll summarise it.",
                    List.of(), ms ? List.of("Permohonan menunggu semakan") : List.of("Applications waiting for review"));
        }
        ApplicationFacts f = found.get();
        List<Check> missing = f.missing();
        StringBuilder text = new StringBuilder();
        if (ms) {
            text.append(f.fullName()).append(" · ").append(f.product()).append("\n")
                    .append("Status: ").append(statusLabel(f.status(), true)).append(" · diterima ").append(ago(f.receivedAt(), true)).append(".\n");
            text.append(missing.isEmpty() ? "Semakan dokumen: lengkap.\n"
                    : "Masih kurang:\n" + bullets(missing.stream().map(Check::labelMs).toList()));
            text.append("Penama: ").append(f.nomineeCount());
            if (!f.nomineeRelationships().isEmpty()) text.append(" (").append(String.join(", ", f.nomineeRelationships())).append(")");
            text.append(". Fail dimuat naik: ").append(f.uploadedFiles()).append(".\n");
            if (f.incomeBand() != null) text.append("Julat pendapatan: ").append(f.incomeBand()).append(".\n");
            if (f.correctionPending()) text.append("Permintaan pembetulan masih belum dijawab oleh pelanggan.\n");
            if (quotationStarted(f)) text.append("Quotation: ").append(f.quotationStatus()).append(", ").append(rm(f.quotationTotal())).append(".\n");
            if (f.planFinder() != null && f.planFinder().hasHealthAnswer()) text.append("Ada jawapan kesihatan dalam panel Plan Finder. Semak sebelum buat quotation.\n");
            text.append("Langkah seterusnya: ").append(nextStep(f, true));
        } else {
            text.append(f.fullName()).append(" · ").append(f.product()).append("\n")
                    .append("Status: ").append(statusLabel(f.status(), false)).append(" · received ").append(ago(f.receivedAt(), false)).append(".\n");
            text.append(missing.isEmpty() ? "Document check: complete.\n"
                    : "Still missing:\n" + bullets(missing.stream().map(Check::labelEn).toList()));
            text.append("Nominees: ").append(f.nomineeCount());
            if (!f.nomineeRelationships().isEmpty()) text.append(" (").append(String.join(", ", f.nomineeRelationships())).append(")");
            text.append(". Uploaded files: ").append(f.uploadedFiles()).append(".\n");
            if (f.incomeBand() != null) text.append("Income band: ").append(f.incomeBand()).append(".\n");
            if (f.correctionPending()) text.append("A correction request is still waiting for the customer.\n");
            if (quotationStarted(f)) text.append("Quotation: ").append(f.quotationStatus()).append(", ").append(rm(f.quotationTotal())).append(".\n");
            if (f.planFinder() != null && f.planFinder().hasHealthAnswer()) text.append("There is a health answer in the Plan Finder panel. Check it before quoting.\n");
            text.append("Next step: ").append(nextStep(f, false));
        }

        String source = "rules";
        String note = aiApplicationNote(f, ms);
        if (note != null) {
            text.append("\n\n").append(ms ? "Nota AI: " : "AI note: ").append(note);
            source = "ai";
        }
        List<Item> link = List.of(new Item(f.fullName(), f.product(), "/admin/applications/" + f.id(),
                f.status().name(), "status-" + f.status().name().toLowerCase(Locale.ROOT)));
        List<String> next = missing.isEmpty()
                ? (ms ? List.of("Draf mesej kepada pelanggan ini") : List.of("Draft a message to this customer"))
                : (ms ? List.of("Draf mesej minta dokumen yang kurang") : List.of("Draft a message asking for the missing items"));
        return new AssistantReply(text.toString().trim(), link, null, next, source);
    }

    /** An empty internal draft quotation is noise; show it once it has items or was published. */
    private static boolean quotationStarted(ApplicationFacts f) {
        return f.quotationStatus() != null
                && (!"DRAFT".equals(f.quotationStatus()) || (f.quotationTotal() != null && f.quotationTotal().signum() > 0));
    }

    private static String nextStep(ApplicationFacts f, boolean ms) {
        boolean complete = f.missing().isEmpty();
        return switch (f.status()) {
            case SUBMITTED, UNDER_REVIEW -> complete
                    ? (ms ? "maklumat lengkap. Semak dokumen, kemudian bina quotation." : "details are complete. Check the documents, then build a quotation.")
                    : (ms ? "hantar permintaan pembetulan untuk perkara yang kurang." : "send a correction request for the missing items.");
            case NEEDS_INFO -> ms ? "tunggu pelanggan menghantar semula, atau hubungi mereka." : "wait for the customer to resubmit, or contact them.";
            case QUOTED, PAYMENT_PENDING -> ms ? "susul bayaran dengan pelanggan." : "follow up on payment with the customer.";
            case PAID -> ms ? "bayaran diterima. Teruskan proses polisi dan tutup permohonan." : "payment received. Continue the policy process and close the application.";
            default -> ms ? "tiada tindakan segera diperlukan." : "no immediate action needed.";
        };
    }

    /** Short AI commentary from anonymised facts only. Returns null when Gemini can't help. */
    private String aiApplicationNote(ApplicationFacts f, boolean ms) {
        if (!geminiClient.isConfigured()) {
            return null;
        }
        StringBuilder facts = new StringBuilder();
        facts.append("Product applied for: ").append(f.product()).append('\n');
        if (!f.productRequirements().isEmpty()) {
            facts.append("Product requirements:\n").append(bullets(f.productRequirements()));
        }
        facts.append("Application status: ").append(f.status()).append(", waiting ")
                .append(ChronoUnit.DAYS.between(f.receivedAt(), LocalDateTime.now())).append(" days\n");
        f.checks().forEach(c -> facts.append("Check - ").append(c.labelEn()).append(": ").append(c.ok() ? "provided" : "MISSING").append('\n'));
        facts.append("Nominees: ").append(f.nomineeCount());
        if (!f.nomineeRelationships().isEmpty()) facts.append(" (relationships: ").append(String.join(", ", f.nomineeRelationships())).append(')');
        facts.append('\n');
        if (f.incomeBand() != null) facts.append("Annual income band: ").append(f.incomeBand()).append('\n');
        if (f.correctionPending()) facts.append("A correction request is pending with the customer\n");
        if (quotationStarted(f)) facts.append("Quotation status: ").append(f.quotationStatus()).append('\n');
        PlanFinderSnapshot pf = f.planFinder();
        if (pf != null) {
            facts.append("Plan Finder answers: age band ").append(pf.ageBand()).append(", marital status ").append(pf.maritalStatus())
                    .append(", children ").append(pf.childrenBand()).append(", goals ").append(pf.goals())
                    .append(", existing coverage ").append(pf.existingCoverage()).append(", budget ").append(pf.budgetBand())
                    .append(", occupation class ").append(pf.occupationClass()).append('\n');
        }
        String system = """
                You help a licensed Takaful agent at Muqmeen Group review an application before quoting.
                You get anonymised facts only. In 2-3 short sentences: say whether it looks ready to quote,
                what to verify against the product requirements, and any fit concern between the product and
                the Plan Finder answers (if given). Do not repeat the checklist line by line.
                """ + STYLE_RULES + (ms ? "\nWrite in Bahasa Melayu." : "\nWrite in English.");
        return ask(system, scrub(facts.toString(), f.fullName(), f.firstName(), f.email(), f.phone()), 1);
    }

    // ================================================================ drafts

    private AssistantReply draft(AssistantRoute r, Context ctx, String request, List<String> previousAsks) {
        boolean ms = r.malay();
        Long appId = r.recordId() != null ? r.recordId() : ("application".equals(ctx.type()) ? ctx.id() : null);
        Optional<ApplicationFacts> app = data.applicationFacts(appId);
        Optional<ConsultationFacts> consult = app.isEmpty() && "consultation".equals(ctx.type())
                ? data.consultationFacts(ctx.id()) : Optional.empty();
        if (app.isEmpty() && consult.isEmpty()) {
            return AssistantReply.rules(ms
                            ? "Buka halaman permohonan atau konsultasi pelanggan dahulu, kemudian minta draf. Saya akan guna nama pertama dan butiran yang berkaitan sahaja."
                            : "Open the customer's application or consultation page first, then ask for a draft. I'll only use their first name and the relevant details.",
                    List.of(), List.of());
        }

        String firstName, phone, email, fullName, preferred;
        StringBuilder facts = new StringBuilder();
        String fallback;
        if (app.isPresent()) {
            ApplicationFacts f = app.get();
            firstName = f.firstName(); phone = f.phone(); email = f.email(); fullName = f.fullName(); preferred = null;
            facts.append("Customer first name: ").append(firstName).append('\n')
                    .append("Product: ").append(f.product()).append('\n')
                    .append("Application status: ").append(statusLabel(f.status(), false)).append('\n');
            if (!f.missing().isEmpty()) {
                facts.append("Items still missing from the application:\n").append(bullets(f.missing().stream().map(Check::labelEn).toList()));
            }
            if (f.quotationStatus() != null) facts.append("Quotation status: ").append(f.quotationStatus()).append('\n');
            fallback = fallbackAppDraft(f, ms);
        } else {
            ConsultationFacts c = consult.get();
            firstName = c.firstName(); phone = c.phone(); email = c.email(); fullName = c.fullName(); preferred = c.preferredContact();
            facts.append("Customer first name: ").append(firstName).append('\n')
                    .append("They requested a consultation").append(c.topic() != null ? " about: " + c.topic() : "").append('\n')
                    .append("Consultation status: ").append(c.status()).append('\n');
            fallback = fallbackConsultDraft(c, ms);
        }

        String channel = request != null && request.toLowerCase(Locale.ROOT).matches(".*\\b(emel|email|e-mel)\\b.*") ? "email"
                : preferred != null && preferred.toLowerCase(Locale.ROOT).contains("email") ? "email" : "whatsapp";
        String system = """
                You write short, warm, professional messages from Muqmeen Group (a PruBSN Takaful agency in
                Malaysia) to a customer. Use only the facts given. Greet the customer by first name, state the
                purpose clearly, ask for exactly what is needed, and end with "Terima kasih" / "Thank you" and
                the sign-off "Pasukan Muqmeen Group" (Malay) or "Muqmeen Group team" (English).
                Do not invent amounts, dates, policy numbers or links. Do not include placeholders in brackets.
                """ + ("whatsapp".equals(channel) ? "It will be sent on WhatsApp: keep it under 90 words, no subject line."
                : "It will be sent by email: start with a line 'Subjek: ...' (Malay) or 'Subject: ...' (English), under 140 words.")
                + "\n" + STYLE_RULES
                + "\nWrite in " + (draftInEnglish(request, ms) ? "English" : "Bahasa Melayu") + ".";
        String earlier = previousAsks == null || previousAsks.isEmpty() ? null : previousAsks.get(previousAsks.size() - 1);
        String prompt = facts + (earlier != null ? "The agent's previous request (for context): " + earlier + "\n" : "")
                + "What the agent wants this message to do: " + (request == null ? "" : request);
        String written = ask(system, scrub(prompt, fullName, firstName, email, phone), 1);
        String source = written != null ? "ai" : "rules";
        String text = written != null ? written : fallback;

        String intro = ms ? "Ini draf untuk " + firstName + ". Edit dahulu jika perlu, kemudian salin atau buka terus di WhatsApp/emel. Saya tidak menghantar apa-apa sendiri."
                : "Here's a draft for " + firstName + ". Edit it if needed, then copy it or open it in WhatsApp/email. I don't send anything myself.";
        if (written == null && geminiClient.isConfigured()) {
            intro += ms ? " (Gemini sibuk sekarang, jadi ini templat asas.)" : " (Gemini is busy right now, so this is a basic template.)";
        }
        return new AssistantReply(intro, List.of(), new Draft(text, firstName, phone, email, channel),
                ms ? List.of("Draf versi lebih pendek", "Draf dalam Bahasa Inggeris") : List.of("Draft a shorter version", "Draft it in Malay"), source);
    }

    private static boolean draftInEnglish(String request, boolean ms) {
        String m = request == null ? "" : request.toLowerCase(Locale.ROOT);
        if (m.contains("inggeris") || m.contains("english")) return true;
        if (m.contains("melayu") || m.contains("malay") || m.contains(" bm")) return false;
        return !ms;
    }

    private static String fallbackAppDraft(ApplicationFacts f, boolean ms) {
        List<Check> missing = f.missing();
        if (ms) {
            if (!missing.isEmpty()) {
                return "Assalamualaikum " + f.firstName() + ",\n\nTerima kasih kerana memohon " + f.product()
                        + ". Untuk meneruskan semakan, kami perlukan:\n" + bullets(missing.stream().map(Check::labelMs).toList())
                        + "\nAnda boleh kemas kini permohonan melalui akaun anda.\n\nTerima kasih,\nPasukan Muqmeen Group";
            }
            if (f.status() == ApplicationStatus.QUOTED || f.status() == ApplicationStatus.PAYMENT_PENDING) {
                return "Assalamualaikum " + f.firstName() + ",\n\nQuotation untuk " + f.product()
                        + " sudah tersedia dalam akaun anda. Jika ada soalan sebelum membuat bayaran, kami sedia membantu.\n\nTerima kasih,\nPasukan Muqmeen Group";
            }
            return "Assalamualaikum " + f.firstName() + ",\n\nKami sedang menyemak permohonan " + f.product()
                    + " anda dan akan menghubungi anda tidak lama lagi.\n\nTerima kasih,\nPasukan Muqmeen Group";
        }
        if (!missing.isEmpty()) {
            return "Hi " + f.firstName() + ",\n\nThank you for applying for " + f.product()
                    + ". To continue the review we still need:\n" + bullets(missing.stream().map(Check::labelEn).toList())
                    + "\nYou can update the application from your account.\n\nThank you,\nMuqmeen Group team";
        }
        if (f.status() == ApplicationStatus.QUOTED || f.status() == ApplicationStatus.PAYMENT_PENDING) {
            return "Hi " + f.firstName() + ",\n\nYour quotation for " + f.product()
                    + " is ready in your account. If you have any questions before paying, we're happy to help.\n\nThank you,\nMuqmeen Group team";
        }
        return "Hi " + f.firstName() + ",\n\nWe're reviewing your " + f.product()
                + " application and will be in touch shortly.\n\nThank you,\nMuqmeen Group team";
    }

    private static String fallbackConsultDraft(ConsultationFacts c, boolean ms) {
        String about = c.topic() != null ? c.topic() : (ms ? "perlindungan Takaful" : "Takaful protection");
        return ms
                ? "Assalamualaikum " + c.firstName() + ",\n\nTerima kasih kerana menghubungi Muqmeen Group tentang " + about
                + ". Bila masa yang sesuai untuk kami berbincang dengan anda?\n\nTerima kasih,\nPasukan Muqmeen Group"
                : "Hi " + c.firstName() + ",\n\nThank you for contacting Muqmeen Group about " + about
                + ". When would be a good time for a quick call?\n\nThank you,\nMuqmeen Group team";
    }

    // ================================================================ product reference

    private AssistantReply products(AssistantRoute r, String message, Context ctx) {
        boolean ms = r.malay();
        List<ProductFacts> all = data.productFacts();
        if (all.isEmpty()) {
            return AssistantReply.rules(ms ? "Tiada produk aktif dalam sistem sekarang." : "There are no active products in the system right now.",
                    List.of(), List.of());
        }
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        Optional<String> onPage = "product".equals(ctx.type()) ? data.productName(ctx.id()) : Optional.empty();
        List<ProductFacts> mentioned = all.stream()
                .filter(p -> m.contains(p.name().toLowerCase(Locale.ROOT))
                        || r.products().stream().anyMatch(n -> p.name().toLowerCase(Locale.ROOT).contains(n.toLowerCase(Locale.ROOT)))
                        || onPage.map(n -> n.equals(p.name())).orElse(false))
                .toList();

        if (geminiClient.isConfigured()) {
            StringBuilder kb = new StringBuilder("ACTIVE PRODUCTS (the only facts you may use)\n");
            all.forEach(p -> kb.append(describe(p)).append('\n'));
            String system = """
                    You are the product reference for agents at Muqmeen Group, a PruBSN Takaful agency. Answer the
                    agent's question using ONLY the product facts below. When comparing, be concrete about who each
                    plan suits. If the facts don't cover something (premiums, exact limits), say so and suggest
                    checking the official brochure or PruBSN. Keep it under 150 words.
                    """ + STYLE_RULES + (ms ? "\nWrite in Bahasa Melayu." : "\nWrite in English.") + "\n\n" + kb
                    + (onPage.isPresent() ? "\nThe agent is currently viewing the product: " + onPage.get() : "");
            String answer = ask(system, message, 2);
            if (answer != null) {
                return new AssistantReply(answer, productItems(mentioned), null, List.of(), "ai");
            }
        }
        List<ProductFacts> shown = mentioned.isEmpty() ? all : mentioned;
        StringBuilder text = new StringBuilder(geminiClient.isConfigured()
                ? (ms ? "Gemini sibuk sekarang, jadi ini maklumat terus dari sistem.\n" : "Gemini is busy right now, so here are the details straight from the system.\n")
                : "");
        text.append(ms
                ? (mentioned.isEmpty() ? "Produk aktif dalam sistem:\n" : "Maklumat produk dari sistem:\n")
                : (mentioned.isEmpty() ? "Active products in the system:\n" : "Product details from the system:\n"));
        shown.stream().limit(6).forEach(p -> {
            text.append("• ").append(p.name());
            if (p.summary() != null) text.append(": ").append(p.summary());
            text.append('\n');
            if (!mentioned.isEmpty()) {
                if (p.eligibility() != null) text.append("  ").append(ms ? "Kelayakan: " : "Eligibility: ").append(p.eligibility()).append('\n');
                p.benefits().stream().limit(4).forEach(b -> text.append("  - ").append(b).append('\n'));
            }
        });
        return AssistantReply.rules(text.toString().trim(), productItems(shown.stream().limit(6).toList()), List.of());
    }

    private static String describe(ProductFacts p) {
        StringBuilder sb = new StringBuilder("- ").append(p.name());
        if (p.category() != null) sb.append(" [").append(p.category()).append(']');
        if (p.summary() != null) sb.append(": ").append(p.summary());
        if (p.details() != null) sb.append(" Details: ").append(p.details());
        if (p.coveragePurpose() != null) sb.append(" Purpose: ").append(p.coveragePurpose());
        if (p.eligibility() != null) sb.append(" Eligibility: ").append(p.eligibility());
        if (!p.benefits().isEmpty()) sb.append(" Benefits: ").append(String.join("; ", p.benefits()));
        if (!p.coverage().isEmpty()) sb.append(" Coverage: ").append(String.join("; ", p.coverage()));
        if (!p.requirements().isEmpty()) sb.append(" Requirements: ").append(String.join("; ", p.requirements()));
        if (p.terms() != null) sb.append(" Terms: ").append(p.terms());
        return sb.toString();
    }

    private static List<Item> productItems(List<ProductFacts> products) {
        return products.stream().map(p -> new Item(p.name(), p.category(), "/admin/products/" + p.id(), null, null)).toList();
    }

    // ================================================================ general

    private AssistantReply general(AssistantRoute r, String message, List<String> previousAsks) {
        boolean ms = r.malay();
        if (geminiClient.isConfigured()) {
            String system = """
                    You are the assistant inside the admin area of Muqmeen Group's Takaful system. Help agents
                    use the system and answer general Takaful questions (Shariah concepts, Hibah, nominees, process).
                    How the system works: customers submit an application (status SUBMITTED) -> an agent reviews it
                    (UNDER_REVIEW) and may send a correction request (NEEDS_INFO) -> the agent builds and publishes a
                    quotation (QUOTED) -> the customer pays online via ToyyibPay (PAYMENT_PENDING, then PAID) -> CLOSED.
                    Rejected applications are REJECTED. Consultation requests from the website move NEW -> CONTACTED ->
                    SCHEDULED -> COMPLETED/CLOSED. The Plan Finder questionnaire suggests plans and is shown to agents
                    on linked applications. Admin pages: Dashboard, Consultations, Customers, Products, Website content.
                    You can also: list applications to review, unpaid quotations, corrections, open consultations,
                    stats, search records, summarise an application and draft customer messages — suggest those when
                    useful. You cannot change data. Politely decline anything unrelated to this work.
                    Keep answers under 120 words.
                    """ + STYLE_RULES + (ms ? "\nWrite in Bahasa Melayu." : "\nWrite in English.");
            List<GeminiContent> contents = new ArrayList<>();
            if (previousAsks != null) {
                previousAsks.stream().skip(Math.max(0, previousAsks.size() - 3))
                        .forEach(q -> contents.add(new GeminiContent("user", List.of(new GeminiPart(q)))));
            }
            contents.add(new GeminiContent("user", List.of(new GeminiPart(message))));
            try {
                return new AssistantReply(clean(geminiClient.generateQuick(system, contents, 2)), List.of(), null, List.of(), "ai");
            } catch (GeminiException e) {
                log.warn("Admin assistant: Gemini unavailable for general answer. cause={}", e.getMessage());
            }
        }
        String busy = geminiClient.isConfigured()
                ? (ms ? "Gemini sibuk sekarang, jadi saya tak dapat jawab soalan umum itu. " : "Gemini is busy right now, so I can't answer that general question. ")
                : "";
        return AssistantReply.rules(busy + (ms
                        ? "Saya boleh bantu dengan:\n• Permohonan menunggu semakan\n• Pelanggan yang belum bayar\n• Permohonan menunggu pembetulan\n• Konsultasi baru\n• Statistik hari ini, minggu ini atau bulan ini\n• Cari pelanggan atau permohonan\n• Ringkaskan permohonan (buka permohonan dahulu)\n• Draf mesej WhatsApp atau emel\n• Rujukan produk"
                        : "I can help with:\n• Applications waiting for review\n• Customers who haven't paid\n• Applications waiting on corrections\n• New consultations\n• Stats for today, this week or this month\n• Finding a customer or application\n• Summarising an application (open it first)\n• Drafting a WhatsApp or email message\n• Product reference"),
                List.of(), ms ? List.of("Permohonan menunggu semakan", "Statistik bulan ini") : List.of("Applications to review", "Stats this month"));
    }

    // ================================================================ helpers

    private String ask(String system, String prompt, int attempts) {
        if (!geminiClient.isConfigured()) {
            return null;
        }
        try {
            return clean(geminiClient.generateQuick(system, List.of(new GeminiContent("user", List.of(new GeminiPart(prompt)))), attempts));
        } catch (GeminiException e) {
            log.warn("Admin assistant: Gemini unavailable, using built-in answer. cause={}", e.getMessage());
            return null;
        }
    }

    /**
     * Last line of defence before a prompt leaves the server: removes the record's full name
     * (keeping only the first name), email and phone number wherever they appear.
     */
    static String scrub(String text, String fullName, String firstName, String email, String phone) {
        String out = text;
        if (email != null && !email.isBlank()) {
            out = out.replace(email, "[email]");
        }
        if (phone != null && !phone.isBlank()) {
            out = out.replace(phone, "[phone]");
            String digits = phone.replaceAll("\\D", "");
            if (digits.length() >= 7) {
                out = out.replace(digits, "[phone]");
            }
        }
        if (fullName != null && !fullName.isBlank()) {
            out = out.replace(fullName, firstName == null ? "[customer]" : firstName);
            for (String part : fullName.trim().split("\\s+")) {
                if (part.length() >= 3 && (firstName == null || !part.equalsIgnoreCase(firstName))
                        && !List.of("bin", "binti", "bt", "bte", "a/l", "a/p").contains(part.toLowerCase(Locale.ROOT))) {
                    out = out.replaceAll("(?i)\\b" + Pattern.quote(part) + "\\b", "");
                }
            }
        }
        return out;
    }

    private static String clean(String text) {
        if (text == null) {
            return null;
        }
        String out = MARKDOWN.matcher(text).replaceAll("");
        out = BULLET.matcher(out).replaceAll("• ");
        return out.trim();
    }

    private List<Item> appItems(List<AppRow> rows, boolean ms, boolean withQuote) {
        return rows.stream().limit(LIST_LIMIT).map(a -> new Item(a.name(),
                withQuote ? join(a.product(), rm(a.quoteTotal()), (ms ? "quotation " : "quoted ") + ago(a.quotedAt(), ms))
                        : join(a.product(), (ms ? "dihantar " : "submitted ") + ago(a.receivedAt(), ms)),
                "/admin/applications/" + a.id(), statusLabel(a.status(), ms), "status-" + a.status().name().toLowerCase(Locale.ROOT))).toList();
    }

    private static String more(int size, boolean ms) {
        return size > LIST_LIMIT ? (ms ? " (Menunjukkan " + LIST_LIMIT + " yang pertama.)" : " (Showing the first " + LIST_LIMIT + ".)") : "";
    }

    static String statusLabel(ApplicationStatus s, boolean ms) {
        return switch (s) {
            case DRAFT -> ms ? "Draf" : "Draft";
            case SUBMITTED -> ms ? "Dihantar" : "Submitted";
            case UNDER_REVIEW -> ms ? "Dalam semakan" : "Under review";
            case NEEDS_INFO -> ms ? "Perlu maklumat" : "Needs info";
            case QUOTED -> ms ? "Quotation dihantar" : "Quoted";
            case PAYMENT_PENDING -> ms ? "Bayaran belum selesai" : "Payment pending";
            case PAID -> ms ? "Dibayar" : "Paid";
            case REJECTED -> ms ? "Ditolak" : "Rejected";
            case CLOSED -> ms ? "Ditutup" : "Closed";
        };
    }

    static String ago(LocalDateTime when, boolean ms) {
        if (when == null) {
            return "";
        }
        long days = ChronoUnit.DAYS.between(when.toLocalDate(), LocalDateTime.now().toLocalDate());
        if (days <= 0) return ms ? "hari ini" : "today";
        if (days == 1) return ms ? "semalam" : "yesterday";
        return ms ? days + " hari lalu" : days + " days ago";
    }

    private static String rm(BigDecimal amount) {
        NumberFormat f = NumberFormat.getNumberInstance(Locale.US);
        f.setMinimumFractionDigits(2);
        f.setMaximumFractionDigits(2);
        return "RM " + f.format(amount == null ? BigDecimal.ZERO : amount);
    }

    private static String bullets(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        lines.forEach(l -> sb.append("• ").append(l).append('\n'));
        return sb.toString();
    }

    private static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            if (sb.length() > 0) sb.append(" · ");
            sb.append(p);
        }
        return sb.toString();
    }

    /** The admin page the question was asked from: type is "application", "consultation", "product", "customer" or null. */
    public record Context(String type, Long id) {
        public static final Context NONE = new Context(null, null);
    }
}
