package com.muqmeen.takaful.service.assistant;

import com.muqmeen.takaful.domain.ApplicationNominee;
import com.muqmeen.takaful.domain.ApplicationStatus;
import com.muqmeen.takaful.domain.ConsultationApplication;
import com.muqmeen.takaful.domain.ConsultationStatus;
import com.muqmeen.takaful.domain.ContactInquiry;
import com.muqmeen.takaful.domain.PlanFinderResponse;
import com.muqmeen.takaful.domain.Product;
import com.muqmeen.takaful.domain.ProductBenefit;
import com.muqmeen.takaful.domain.ProductRequirement;
import com.muqmeen.takaful.domain.Quotation;
import com.muqmeen.takaful.repository.ConsultationApplicationRepository;
import com.muqmeen.takaful.repository.ContactInquiryRepository;
import com.muqmeen.takaful.repository.PaymentRepository;
import com.muqmeen.takaful.repository.PlanFinderResponseRepository;
import com.muqmeen.takaful.repository.ProductRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Read-only data access for the admin assistant. Every method returns plain records (no JPA
 * entities) so the caller can talk to Gemini after the transaction has closed, and so it is
 * explicit which fields exist at all — the assistant service decides which of them may be sent
 * to the model.
 */
@Service
@Transactional(readOnly = true)
public class AssistantDataService {

    static final List<ApplicationStatus> TO_REVIEW = List.of(ApplicationStatus.SUBMITTED, ApplicationStatus.UNDER_REVIEW);
    static final List<ApplicationStatus> AWAITING_PAYMENT = List.of(ApplicationStatus.QUOTED, ApplicationStatus.PAYMENT_PENDING);

    /** Leading name parts that are titles/patronymic prefixes rather than what people are called. */
    private static final Set<String> NAME_PREFIXES = Set.of("mohd", "muhammad", "mohamad", "mohammad", "mohamed", "muhd", "md",
            "abdul", "abd", "wan", "nik", "tengku", "tunku", "syed", "sharifah", "dato", "datuk", "datin", "dr", "dr.", "haji", "hajah", "puan", "encik", "cik");

    private final ConsultationApplicationRepository applicationRepository;
    private final ContactInquiryRepository inquiryRepository;
    private final PaymentRepository paymentRepository;
    private final PlanFinderResponseRepository planFinderRepository;
    private final ProductRepository productRepository;

    public AssistantDataService(ConsultationApplicationRepository applicationRepository,
                                ContactInquiryRepository inquiryRepository,
                                PaymentRepository paymentRepository,
                                PlanFinderResponseRepository planFinderRepository,
                                ProductRepository productRepository) {
        this.applicationRepository = applicationRepository;
        this.inquiryRepository = inquiryRepository;
        this.paymentRepository = paymentRepository;
        this.planFinderRepository = planFinderRepository;
        this.productRepository = productRepository;
    }

    // ---------------------------------------------------------------- lists

    /** Submitted / under-review applications, oldest first (they have waited longest). */
    public List<AppRow> pendingReview() {
        return applications(TO_REVIEW).stream().sorted(Comparator.comparing(AppRow::receivedAt)).toList();
    }

    public List<AppRow> needsInfo() {
        return applications(List.of(ApplicationStatus.NEEDS_INFO)).stream()
                .sorted(Comparator.comparing(AppRow::receivedAt)).toList();
    }

    /** Quoted but unpaid applications whose quotation is at least {@code minDays} old, oldest first. */
    public List<AppRow> awaitingPayment(int minDays) {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(minDays);
        return applications(AWAITING_PAYMENT).stream()
                .filter(a -> minDays <= 0 || a.quotedAt().isBefore(cutoff))
                .sorted(Comparator.comparing(AppRow::quotedAt))
                .toList();
    }

    /** Open consultation requests (not completed/closed), newest first. */
    public List<ConsultRow> openConsultations() {
        return inquiryRepository.findAllByOrderByCreatedAtDesc().stream()
                .filter(c -> !ConsultationStatus.COMPLETED.name().equals(c.getStatus())
                        && !ConsultationStatus.CLOSED.name().equals(c.getStatus()))
                .map(AssistantDataService::toConsultRow)
                .toList();
    }

    public SearchResult search(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (q.length() < 2) {
            return new SearchResult(List.of(), List.of());
        }
        List<AppRow> apps = applicationRepository.findAllByOrderByCreatedAtDesc().stream()
                .filter(a -> a.getStatus() != ApplicationStatus.DRAFT)
                .filter(a -> contains(a.getApplicantFullName(), q) || contains(a.getEmail(), q)
                        || contains(a.getProduct().getName(), q))
                .limit(8)
                .map(AssistantDataService::toAppRow)
                .toList();
        List<ConsultRow> consults = inquiryRepository.findAllByOrderByCreatedAtDesc().stream()
                .filter(c -> contains(c.getFullName(), q) || contains(c.getEmail(), q) || contains(c.getTopic(), q))
                .limit(6)
                .map(AssistantDataService::toConsultRow)
                .toList();
        return new SearchResult(apps, consults);
    }

    // ---------------------------------------------------------------- stats

    public Stats stats(String period) {
        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        LocalDateTime from = switch (period) {
            case "today" -> today.atStartOfDay();
            case "week" -> today.minusDays(6).atStartOfDay();
            default -> today.withDayOfMonth(1).atStartOfDay();
        };
        List<ConsultationApplication> all = applicationRepository.findAllByOrderByCreatedAtDesc().stream()
                .filter(a -> a.getStatus() != ApplicationStatus.DRAFT)
                .toList();
        long received = all.stream().filter(a -> !receivedAt(a).isBefore(from)).count();
        long toReview = all.stream().filter(a -> TO_REVIEW.contains(a.getStatus())).count();
        long needsInfo = all.stream().filter(a -> a.getStatus() == ApplicationStatus.NEEDS_INFO).count();
        long awaiting = all.stream().filter(a -> AWAITING_PAYMENT.contains(a.getStatus())).count();
        BigDecimal paid = BigDecimal.valueOf(paymentRepository.sumPaidCentsBetween(from, now.plusMinutes(1))).movePointLeft(2);
        long consultations = inquiryRepository.findAllByOrderByCreatedAtDesc().stream()
                .filter(c -> c.getCreatedAt() != null && !c.getCreatedAt().isBefore(from)).count();
        long planFinder = planFinderRepository.findAll().stream()
                .filter(p -> p.getCreatedAt() != null && !p.getCreatedAt().isBefore(from)).count();
        return new Stats(period, received, toReview, needsInfo, awaiting, paid, consultations, planFinder);
    }

    // ---------------------------------------------------------------- single records

    public Optional<ApplicationFacts> applicationFacts(Long id) {
        if (id == null) {
            return Optional.empty();
        }
        return applicationRepository.findById(id)
                .filter(a -> a.getStatus() != ApplicationStatus.DRAFT)
                .map(this::toFacts);
    }

    public Optional<ConsultationFacts> consultationFacts(Long id) {
        if (id == null) {
            return Optional.empty();
        }
        return inquiryRepository.findById(id).map(c -> new ConsultationFacts(
                c.getId(), c.getFullName(), firstName(c.getFullName()), c.getPhoneNumber(), c.getEmail(),
                blankToNull(c.getTopic()), c.getStatus(), blankToNull(c.getPreferredContact()), c.getCreatedAt()));
    }

    /** Active, non-archived products with everything the product reference may quote. */
    public List<ProductFacts> productFacts() {
        return productRepository.findAllByActiveTrueAndArchivedFalseOrderByFeaturedDescNameAsc().stream()
                .map(AssistantDataService::toProductFacts)
                .toList();
    }

    public Optional<String> productName(Long id) {
        return id == null ? Optional.empty() : productRepository.findById(id).map(Product::getName);
    }

    // ---------------------------------------------------------------- mapping

    private List<AppRow> applications(List<ApplicationStatus> statuses) {
        return applicationRepository.findAllByOrderByCreatedAtDesc().stream()
                .filter(a -> statuses.contains(a.getStatus()))
                .map(AssistantDataService::toAppRow)
                .toList();
    }

    private static AppRow toAppRow(ConsultationApplication a) {
        Quotation q = a.getQuotation();
        LocalDateTime quotedAt = q == null ? receivedAt(a)
                : q.getPublishedAt() != null ? q.getPublishedAt()
                : q.getUpdatedAt() != null ? q.getUpdatedAt() : receivedAt(a);
        return new AppRow(a.getId(), a.getApplicantFullName(), a.getProduct().getName(), a.getStatus(),
                receivedAt(a), q == null ? null : q.selectedTotal(), quotedAt);
    }

    private static ConsultRow toConsultRow(ContactInquiry c) {
        String about = c.getTopic() != null && !c.getTopic().isBlank() ? c.getTopic() : c.getSubject();
        return new ConsultRow(c.getId(), c.getFullName(), about, c.getStatus(), blankToNull(c.getPreferredContact()), c.getCreatedAt());
    }

    private ApplicationFacts toFacts(ConsultationApplication a) {
        List<Check> checks = new ArrayList<>();
        checks.add(new Check("IC (front)", "IC (depan)", a.getIcFrontFile() != null));
        checks.add(new Check("IC (back)", "IC (belakang)", a.getIcBackFile() != null));
        checks.add(new Check("Signature", "Tandatangan", a.getSignatureFile() != null));
        checks.add(new Check("At least one nominee", "Sekurang-kurangnya seorang penama", !a.getNominees().isEmpty()));
        checks.add(new Check("Home address", "Alamat rumah", notBlank(a.getHomeAddress())));
        checks.add(new Check("Occupation", "Pekerjaan", notBlank(a.getOccupation())));
        checks.add(new Check("Employer", "Majikan", notBlank(a.getEmployerName())));
        checks.add(new Check("Annual income", "Pendapatan tahunan", a.getAnnualIncome() != null && a.getAnnualIncome().signum() > 0));
        checks.add(new Check("Claim bank details", "Butiran bank tuntutan", notBlank(a.getBankName()) && notBlank(a.getBankAccountNumber())));
        checks.add(new Check("Height and weight", "Tinggi dan berat", a.getHeightCm() != null && a.getWeightKg() != null));

        List<String> relationships = a.getNominees().stream()
                .map(ApplicationNominee::getRelationship)
                .filter(AssistantDataService::notBlank)
                .map(r -> r.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
        boolean correctionPending = a.getCorrectionRequestedAt() != null
                && (a.getCorrectionResolvedAt() == null || a.getCorrectionResolvedAt().isBefore(a.getCorrectionRequestedAt()));

        Quotation q = a.getQuotation();
        PlanFinderSnapshot pf = planFinderRepository.findFirstByApplicationOrderByCreatedAtDesc(a)
                .map(AssistantDataService::toSnapshot)
                .orElse(null);
        List<String> requirements = a.getProduct().getRequirements().stream()
                .map(ProductRequirement::getRequirementText)
                .filter(AssistantDataService::notBlank)
                .toList();

        return new ApplicationFacts(a.getId(), a.getApplicantFullName(), firstName(a.getApplicantFullName()),
                a.getPhoneNumber(), a.getEmail(), a.getProduct().getName(), requirements, a.getStatus(), receivedAt(a),
                checks, a.getNominees().size(), relationships, incomeBand(a.getAnnualIncome()), correctionPending,
                a.getFiles().size(), q == null ? null : q.getStatus(), q == null ? null : q.selectedTotal(), pf);
    }

    private static PlanFinderSnapshot toSnapshot(PlanFinderResponse p) {
        // Coarse, non-identifying answers only. The health answer is deliberately left out — the
        // assistant only says that one exists so the agent knows to check the Plan Finder panel.
        return new PlanFinderSnapshot(p.getAgeBand(), p.getMaritalStatus(), p.getChildrenBand(), p.getGoals(),
                p.getExistingCoverage(), p.getBudgetBand(), p.getOccupationClass(), notBlank(p.getHealthCondition()));
    }

    private static ProductFacts toProductFacts(Product p) {
        return new ProductFacts(p.getId(), p.getName(), blankToNull(p.getCategoryLabel()),
                firstNonBlank(p.getSummary(), p.getDescription()), blankToNull(p.getDetailedDescription()),
                blankToNull(p.getEligibility()), blankToNull(p.getCoveragePurpose()), blankToNull(p.getTermsNotes()),
                p.getBenefits().stream().map(ProductBenefit::getBenefitText).filter(AssistantDataService::notBlank).toList(),
                p.getCoverageItems().stream()
                        .map(c -> notBlank(c.getItemDescription()) ? c.getItemName() + " — " + c.getItemDescription() : c.getItemName())
                        .filter(AssistantDataService::notBlank).toList(),
                p.getRequirements().stream().map(ProductRequirement::getRequirementText).filter(AssistantDataService::notBlank).toList());
    }

    static LocalDateTime receivedAt(ConsultationApplication a) {
        if (a.getSubmittedAt() != null) {
            return a.getSubmittedAt();
        }
        return a.getCreatedAt() != null ? a.getCreatedAt() : LocalDateTime.now();
    }

    /** A range instead of the exact figure — enough to judge affordability, not to identify anyone. */
    static String incomeBand(BigDecimal income) {
        if (income == null || income.signum() <= 0) {
            return null;
        }
        long v = income.longValue();
        if (v < 24_000) return "below RM24k";
        if (v < 48_000) return "RM24k-48k";
        if (v < 84_000) return "RM48k-84k";
        if (v < 120_000) return "RM84k-120k";
        return "above RM120k";
    }

    /** The name a message would greet the person by — the first word that is not a title/prefix. */
    static String firstName(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return null;
        }
        String[] parts = fullName.trim().split("\\s+");
        for (String part : parts) {
            if (!NAME_PREFIXES.contains(part.toLowerCase(Locale.ROOT))) {
                return capitalize(part);
            }
        }
        return capitalize(parts[0]);
    }

    private static String capitalize(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        return Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    private static boolean contains(String value, String q) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(q);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String blankToNull(String s) {
        return notBlank(s) ? s.trim() : null;
    }

    private static String firstNonBlank(String a, String b) {
        return notBlank(a) ? a.trim() : blankToNull(b);
    }

    // ---------------------------------------------------------------- records

    public record AppRow(Long id, String name, String product, ApplicationStatus status, LocalDateTime receivedAt,
                         BigDecimal quoteTotal, LocalDateTime quotedAt) {
    }

    public record ConsultRow(Long id, String name, String about, String status, String preferredContact, LocalDateTime createdAt) {
    }

    public record SearchResult(List<AppRow> applications, List<ConsultRow> consultations) {
    }

    public record Stats(String period, long applicationsReceived, long toReview, long needsInfo, long awaitingPayment,
                        BigDecimal paidAmount, long consultations, long planFinderUses) {
    }

    public record Check(String labelEn, String labelMs, boolean ok) {
    }

    public record PlanFinderSnapshot(String ageBand, String maritalStatus, String childrenBand, String goals,
                                     String existingCoverage, String budgetBand, String occupationClass,
                                     boolean hasHealthAnswer) {
    }

    /**
     * Everything the assistant knows about one application. Identity fields (fullName, phone,
     * email) are here for the admin's screen and the draft's send buttons only.
     */
    public record ApplicationFacts(Long id, String fullName, String firstName, String phone, String email,
                                   String product, List<String> productRequirements, ApplicationStatus status,
                                   LocalDateTime receivedAt, List<Check> checks, int nomineeCount,
                                   List<String> nomineeRelationships, String incomeBand, boolean correctionPending,
                                   int uploadedFiles, String quotationStatus, BigDecimal quotationTotal,
                                   PlanFinderSnapshot planFinder) {
        public List<Check> missing() {
            return checks.stream().filter(c -> !c.ok()).toList();
        }
    }

    public record ConsultationFacts(Long id, String fullName, String firstName, String phone, String email,
                                    String topic, String status, String preferredContact, LocalDateTime createdAt) {
    }

    public record ProductFacts(Long id, String name, String category, String summary, String details, String eligibility,
                               String coveragePurpose, String terms, List<String> benefits, List<String> coverage,
                               List<String> requirements) {
    }
}
