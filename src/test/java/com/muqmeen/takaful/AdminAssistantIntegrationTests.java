package com.muqmeen.takaful;

import com.muqmeen.takaful.domain.ApplicationStatus;
import com.muqmeen.takaful.domain.ConsultationApplication;
import com.muqmeen.takaful.domain.Customer;
import com.muqmeen.takaful.domain.Product;
import com.muqmeen.takaful.repository.ConsultationApplicationRepository;
import com.muqmeen.takaful.repository.ContactInquiryRepository;
import com.muqmeen.takaful.repository.PaymentRepository;
import com.muqmeen.takaful.repository.PlanFinderResponseRepository;
import com.muqmeen.takaful.repository.ProductRepository;
import com.muqmeen.takaful.service.ContactEmailService;
import com.muqmeen.takaful.service.CustomerService;
import com.muqmeen.takaful.service.ProductService;
import com.muqmeen.takaful.service.chat.GeminiClient;
import com.muqmeen.takaful.service.chat.GeminiContent;
import com.muqmeen.takaful.service.chat.GeminiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "toyyibpay.mode=mock",
        "file-storage.mode=local",
        "file-storage.local-upload-dir=target/test-uploads"
})
@AutoConfigureMockMvc
@ActiveProfiles("dev")
class AdminAssistantIntegrationTests {

    private static final String FULL_NAME = "Aisyah Binti Rahman";
    private static final String EMAIL = "aisyah.private@example.com";
    private static final String PHONE = "0123456789";
    private static final String BANK_ACCOUNT = "5566778899";

    @Autowired private MockMvc mockMvc;
    @Autowired private PlanFinderResponseRepository planFinderRepository;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private ConsultationApplicationRepository applicationRepository;
    @Autowired private ContactInquiryRepository contactInquiryRepository;
    @Autowired private ProductRepository productRepository;
    @Autowired private ProductService productService;
    @Autowired private CustomerService customerService;
    @MockitoBean private GeminiClient geminiClient;
    @MockitoBean private ContactEmailService contactEmailService;

    private ConsultationApplication application;

    @BeforeEach
    void setUp() {
        planFinderRepository.deleteAll();
        paymentRepository.deleteAll();
        applicationRepository.deleteAll();
        contactInquiryRepository.deleteAll();
        productRepository.deleteAll();

        Product product = new Product();
        product.setName("Medic Shield");
        product.setCategoryLabel("Medical");
        product.setSummary("Covers hospital admission and medical bills.");
        product.setDescription("Covers hospital admission and medical bills.");
        product.setIconClass("fa-shield-halved");
        product.setActive(true);
        product = productService.save(product);

        Customer customer = customerService.register(FULL_NAME, "acct." + UUID.randomUUID() + "@example.com", PHONE, "password123");
        ConsultationApplication app = new ConsultationApplication();
        app.setCustomer(customer);
        app.setProduct(product);
        app.setStatus(ApplicationStatus.SUBMITTED);
        app.setApplicantFullName(FULL_NAME);
        app.setEmail(EMAIL);
        app.setPhoneNumber(PHONE);
        app.setOccupation("Teacher");
        app.setAnnualIncome(new BigDecimal("50000"));
        app.setBankName("Bank Islam");
        app.setBankAccountNumber(BANK_ACCOUNT);
        app.setSubmittedAt(LocalDateTime.now().minusDays(3));
        application = applicationRepository.save(app);
    }

    @Test
    void assistantIsAdminOnly() throws Exception {
        mockMvc.perform(ask("Berapa permohonan menunggu semakan?", null, null))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(ask("Berapa permohonan menunggu semakan?", null, null).with(user("user@example.com").roles("USER")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/admin/assistant").with(user("user@example.com").roles("USER")))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(get("/admin/assistant").with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("AI Assistant")))
                .andExpect(content().string(containsString("id=\"assistant-page\"")));
    }

    @Test
    void floatingAssistantIsOnAdminPagesOnly() throws Exception {
        mockMvc.perform(get("/admin/dashboard").with(user("admin").roles("ADMIN")))
                .andExpect(content().string(containsString("/js/admin-assistant.js")));
        mockMvc.perform(get("/"))
                .andExpect(content().string(not(containsString("/js/admin-assistant.js"))));
    }

    @Test
    void dataQuestionsAreAnsweredFromTheDatabaseWithoutGemini() throws Exception {
        mockMvc.perform(ask("Berapa permohonan menunggu semakan?", null, null).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text", containsString("1 permohonan menunggu semakan")))
                .andExpect(jsonPath("$.text", containsString("lebih 2 hari")))
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].title").value(FULL_NAME))
                .andExpect(jsonPath("$.items[0].href").value("/admin/applications/" + application.getId()))
                .andExpect(jsonPath("$.source").value("rules"));

        mockMvc.perform(ask("Applications waiting for review", null, null).with(user("admin").roles("ADMIN")))
                .andExpect(jsonPath("$.text", containsString("1 application is waiting for review")));
        verify(geminiClient, never()).generateQuick(anyString(), anyList(), anyInt());
        verify(geminiClient, never()).generateJsonQuick(anyString(), anyString());
    }

    @Test
    void summaryListsMissingItemsAndSendsOnlyAnonymisedFactsToGemini() throws Exception {
        when(geminiClient.isConfigured()).thenReturn(true);
        when(geminiClient.generateQuick(anyString(), anyList(), anyInt())).thenReturn("Nampak hampir sedia, sahkan dokumen IC.");

        mockMvc.perform(ask("Ringkaskan permohonan ini", "application", application.getId())
                        .content(body("Ringkaskan permohonan ini", "application", application.getId(), "summarize"))
                        .with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text", containsString("Masih kurang")))
                .andExpect(jsonPath("$.text", containsString("IC (depan)")))
                .andExpect(jsonPath("$.text", containsString("RM48k-84k")))
                .andExpect(jsonPath("$.text", containsString("Nota AI: Nampak hampir sedia")))
                .andExpect(jsonPath("$.source").value("ai"));

        assertNoPersonalDataSentToGemini(false);
    }

    @Test
    void draftUsesFirstNameOnlyAndKeepsContactDetailsInTheBrowser() throws Exception {
        when(geminiClient.isConfigured()).thenReturn(true);
        when(geminiClient.generateQuick(anyString(), anyList(), anyInt())).thenReturn("Assalamualaikum Aisyah, sila muat naik IC anda. Terima kasih, Pasukan Muqmeen Group");

        mockMvc.perform(post("/admin/api/assistant").with(csrf()).with(user("admin").roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Draf mesej minta dokumen yang kurang", "application", application.getId(), "draft")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draft.text", containsString("Assalamualaikum Aisyah")))
                .andExpect(jsonPath("$.draft.recipientName").value("Aisyah"))
                .andExpect(jsonPath("$.draft.phone").value(PHONE))
                .andExpect(jsonPath("$.draft.email").value(EMAIL))
                .andExpect(jsonPath("$.draft.channel").value("whatsapp"));

        assertNoPersonalDataSentToGemini(true);
    }

    @Test
    void draftFallsBackToATemplateWhenGeminiFails() throws Exception {
        when(geminiClient.isConfigured()).thenReturn(true);
        when(geminiClient.generateQuick(anyString(), anyList(), anyInt())).thenThrow(new GeminiException("503 UNAVAILABLE"));

        mockMvc.perform(post("/admin/api/assistant").with(csrf()).with(user("admin").roles("ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("Draf mesej", "application", application.getId(), "draft")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.draft.text", containsString("Assalamualaikum Aisyah")))
                .andExpect(jsonPath("$.draft.text", containsString("IC (depan)")))
                .andExpect(jsonPath("$.source").value("rules"));
    }

    @Test
    void routerFallsBackToRulesWhenGeminiAnswersNonsense() throws Exception {
        when(geminiClient.isConfigured()).thenReturn(true);
        when(geminiClient.generateJsonQuick(anyString(), anyString())).thenReturn("not json at all");

        when(geminiClient.generateQuick(anyString(), anyList(), anyInt())).thenThrow(new GeminiException("503 UNAVAILABLE"));
        // Clear data questions never wait for Gemini...
        mockMvc.perform(ask("Siapa belum bayar?", null, null).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text", containsString("Tiada quotation yang belum dibayar")));
        verify(geminiClient, never()).generateJsonQuick(anyString(), anyString());
        // ...and an unclear one falls back to the help list when Gemini can't route or answer it.
        mockMvc.perform(ask("hmm boleh tolong saya?", null, null).with(user("admin").roles("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.text", containsString("Gemini sibuk sekarang")))
                .andExpect(jsonPath("$.text", containsString("Saya boleh bantu dengan")));
    }

    @Test
    void conversationIsSharedThroughTheSessionAndCanBeCleared() throws Exception {
        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(ask("Statistik minggu ini", null, null).session(session).with(user("admin").roles("ADMIN")))
                .andExpect(jsonPath("$.text", containsString("7 hari lepas")))
                .andExpect(jsonPath("$.text", containsString("Permohonan diterima: 1")));

        mockMvc.perform(get("/admin/api/assistant/history").session(session).with(user("admin").roles("ADMIN")))
                .andExpect(jsonPath("$.messages", hasSize(2)))
                .andExpect(jsonPath("$.messages[0].role").value("user"))
                .andExpect(jsonPath("$.messages[0].text").value("Statistik minggu ini"))
                .andExpect(jsonPath("$.messages[1].reply.text", containsString("7 hari lepas")));

        mockMvc.perform(post("/admin/api/assistant/clear").session(session).with(csrf()).with(user("admin").roles("ADMIN")))
                .andExpect(jsonPath("$.messages", hasSize(0)));
        mockMvc.perform(get("/admin/api/assistant/history").session(session).with(user("admin").roles("ADMIN")))
                .andExpect(jsonPath("$.messages", hasSize(0)));
    }

    /** Collects every prompt sent to Gemini and checks no identifying customer data is in it. */
    @SuppressWarnings("unchecked")
    private void assertNoPersonalDataSentToGemini(boolean expectFirstName) {
        ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<List<GeminiContent>> contents = ArgumentCaptor.forClass(List.class);
        verify(geminiClient, atLeastOnce()).generateQuick(system.capture(), contents.capture(), anyInt());

        List<String> sent = new ArrayList<>(system.getAllValues());
        contents.getAllValues().forEach(list -> list.forEach(c -> c.parts().forEach(p -> sent.add(p.text()))));
        String all = String.join("\n", sent);

        assertFalse(all.contains(EMAIL), "email must not be sent to Gemini");
        assertFalse(all.contains(PHONE), "phone must not be sent to Gemini");
        assertFalse(all.contains(BANK_ACCOUNT), "bank account must not be sent to Gemini");
        assertFalse(all.contains("50000"), "exact income must not be sent to Gemini");
        assertFalse(all.contains("Rahman"), "surname must not be sent to Gemini");
        assertFalse(all.contains("Teacher"), "occupation free text must not be sent to Gemini");
        assertTrue(all.contains("Medic Shield"), "the product name is fine to send");
        if (expectFirstName) {
            assertTrue(all.contains("Aisyah"), "drafts may use the first name");
        }
    }

    private MockHttpServletRequestBuilder ask(String message, String contextType, Long contextId) {
        return post("/admin/api/assistant").with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(message, contextType, contextId, null));
    }

    private static String body(String message, String contextType, Long contextId, String action) {
        String context = contextType == null ? "null" : "{\"type\":\"" + contextType + "\",\"id\":" + contextId + "}";
        return "{\"message\":\"" + message + "\",\"context\":" + context + ",\"action\":" + (action == null ? "null" : "\"" + action + "\"") + "}";
    }
}
