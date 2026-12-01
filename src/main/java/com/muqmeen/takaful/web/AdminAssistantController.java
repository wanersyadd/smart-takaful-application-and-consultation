package com.muqmeen.takaful.web;

import com.muqmeen.takaful.service.assistant.AdminAssistantService;
import com.muqmeen.takaful.service.assistant.AssistantReply;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.io.Serializable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Admin AI assistant: the floating panel on every admin page and the full-page view share one
 * conversation, kept in the admin's HTTP session (so it survives page changes and ends at logout).
 * Everything under /admin/** is ADMIN-only in {@code SecurityConfig}.
 */
@Controller
@RequestMapping("/admin")
public class AdminAssistantController {

    static final String SESSION_KEY = "adminAssistantHistory";
    private static final int MAX_STORED_MESSAGES = 40;
    private static final int PREVIOUS_ASKS = 3;
    private static final Set<String> CONTEXT_TYPES = Set.of("application", "consultation", "product", "customer");
    private static final Set<String> ACTIONS = Set.of("summarize", "draft");

    private final AdminAssistantService assistantService;
    private final IpRateLimiter rateLimiter = new IpRateLimiter(20, Duration.ofMinutes(1));

    public AdminAssistantController(AdminAssistantService assistantService) {
        this.assistantService = assistantService;
    }

    @GetMapping("/assistant")
    public String page() {
        return "admin/assistant";
    }

    @GetMapping("/api/assistant/history")
    @ResponseBody
    public Map<String, Object> history(HttpSession session) {
        return Map.of("messages", stored(session));
    }

    @PostMapping("/api/assistant/clear")
    @ResponseBody
    public Map<String, Object> clear(HttpSession session) {
        session.removeAttribute(SESSION_KEY);
        return Map.of("messages", List.of());
    }

    @PostMapping("/api/assistant")
    @ResponseBody
    public ResponseEntity<?> ask(@Valid @RequestBody AskRequest request, HttpServletRequest http) {
        if (!rateLimiter.allow(http)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error",
                    "Too many questions in a short time. Please wait a minute. / Terlalu banyak soalan, sila tunggu seminit."));
        }
        HttpSession session = http.getSession();
        List<String> previousAsks;
        synchronized (session) {
            List<Message> history = stored(session);
            previousAsks = history.stream().filter(m -> "user".equals(m.role())).map(Message::text).toList();
            previousAsks = previousAsks.subList(Math.max(0, previousAsks.size() - PREVIOUS_ASKS), previousAsks.size());
        }

        AdminAssistantService.Context context = AdminAssistantService.Context.NONE;
        if (request.context() != null && CONTEXT_TYPES.contains(request.context().type()) && request.context().id() != null) {
            context = new AdminAssistantService.Context(request.context().type(), request.context().id());
        }
        String action = request.action() != null && ACTIONS.contains(request.action()) ? request.action() : null;
        String question = request.message().trim();

        AssistantReply reply = assistantService.reply(question, previousAsks, context, action);

        synchronized (session) {
            List<Message> history = new ArrayList<>(stored(session));
            history.add(new Message("user", question, null));
            history.add(new Message("assistant", reply.text(), reply));
            if (history.size() > MAX_STORED_MESSAGES) {
                history = new ArrayList<>(history.subList(history.size() - MAX_STORED_MESSAGES, history.size()));
            }
            session.setAttribute(SESSION_KEY, history);
        }
        return ResponseEntity.ok(reply);
    }

    @SuppressWarnings("unchecked")
    private static List<Message> stored(HttpSession session) {
        Object value = session.getAttribute(SESSION_KEY);
        return value instanceof List<?> list ? (List<Message>) list : List.of();
    }

    public record AskRequest(@NotBlank @Size(max = 600) String message, PageContext context, String action) {
    }

    public record PageContext(String type, Long id) {
    }

    public record Message(String role, String text, AssistantReply reply) implements Serializable {
    }
}
