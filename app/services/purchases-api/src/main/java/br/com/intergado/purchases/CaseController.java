package br.com.intergado.purchases;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Cases, their versions and the messages used as evidence. Reads for every role, changes from OPERADOR (Role). */
@RestController
@RequestMapping("/api/cases")
public class CaseController {
    private final CaseService cases;
    private final QuestionService questions;
    private final ExecutionService executions;
    private final DuplicateService duplicates;

    public CaseController(CaseService cases, QuestionService questions, ExecutionService executions, DuplicateService duplicates) {
        this.cases = cases;
        this.questions = questions;
        this.executions = executions;
        this.duplicates = duplicates;
    }

    public record CreateInput(@NotBlank String type, Map<String, String> fields, @Size(max = 500) String reason,
                              @Size(max = 254) String assignee, @Size(max = 100) List<Long> messageIds) {}

    public record UpdateInput(@NotNull @Min(1) Integer baseVersion, Map<String, String> fields,
                              @Size(max = 500) String reason, @Size(max = 254) String assignee) {}

    public record LinkInput(@NotNull @Size(min = 1, max = 100) List<Long> messageIds) {}

    public record ReviewInput(@NotNull Integer version, @Size(max = 500) String note) {}

    public record VoidInput(@NotBlank @Size(max = 500) String reason) {}

    /** otherCaseId null: the file repeated inside this case. */
    public record FlagReviewInput(@NotBlank @Size(max = 64) String sha256, Long otherCaseId, @NotBlank @Size(max = 500) String note) {}

    public record AskInput(@NotNull Integer version, @NotBlank @Size(max = 200) String chatId) {}

    @GetMapping("/types")
    public List<CaseService.TypeView> types() {
        return CaseService.types();
    }

    @GetMapping
    public List<CaseService.Summary> list(@RequestParam(required = false) String type, @RequestParam(required = false) String status) {
        return cases.list(type, status);
    }

    @GetMapping("/{id}")
    public CaseService.Detail get(@PathVariable long id) {
        return cases.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CaseService.Detail create(@Valid @RequestBody CreateInput input, HttpServletRequest request) {
        return cases.create(input.type(), input.fields(), input.reason(), input.assignee(), input.messageIds(), user(request));
    }

    @PutMapping("/{id}")
    public CaseService.Detail update(@PathVariable long id, @Valid @RequestBody UpdateInput input, HttpServletRequest request) {
        return cases.update(id, input.baseVersion(), input.fields(), input.reason(), input.assignee(), user(request));
    }

    @PostMapping("/{id}/messages")
    public CaseService.Detail link(@PathVariable long id, @Valid @RequestBody LinkInput input, HttpServletRequest request) {
        return cases.link(id, input.messageIds(), user(request));
    }

    @DeleteMapping("/{id}/messages/{messageId}")
    public CaseService.Detail unlink(@PathVariable long id, @PathVariable long messageId, HttpServletRequest request) {
        return cases.unlink(id, messageId, user(request));
    }

    /** A decision taken by someone (usually on WhatsApp) and recorded here by an operator. */
    @PostMapping("/{id}/decisions")
    public CaseService.Detail decide(@PathVariable long id, @RequestBody CaseService.DecisionInput input, HttpServletRequest request) {
        return cases.decide(id, input, user(request));
    }

    /** The logged user confirms fields and evidence of the current version. */
    @PostMapping("/{id}/reviews")
    public CaseService.Detail review(@PathVariable long id, @Valid @RequestBody ReviewInput input, HttpServletRequest request) {
        return cases.review(id, input.version(), input.note(), user(request));
    }

    /** Text and chats for the WhatsApp question; OPERADOR (Role), since it lists the authorized chats. */
    @GetMapping("/{id}/ask")
    public QuestionService.Preview askPreview(@PathVariable long id) {
        return questions.preview(id);
    }

    /** Sends the question; the reply that quotes it is linked to the case as a decision candidate. */
    @PostMapping("/{id}/ask")
    public CaseService.Detail ask(@PathVariable long id, @Valid @RequestBody AskInput input, HttpServletRequest request) {
        return questions.ask(id, input.version(), input.chatId(), user(request));
    }

    /** A step of the financial follow-up, confirmed by someone with evidence. */
    @PostMapping("/{id}/execution")
    public CaseService.Detail execute(@PathVariable long id, @RequestBody ExecutionService.Input input, HttpServletRequest request) {
        return executions.record(id, input, user(request));
    }

    @PostMapping("/{id}/execution/{eventId}/void")
    public CaseService.Detail voidExecution(@PathVariable long id, @PathVariable long eventId, @Valid @RequestBody VoidInput input,
                                           HttpServletRequest request) {
        return executions.voidEvent(id, eventId, input.reason(), user(request));
    }

    /** Someone looked at a duplicate signal and says what they found; nothing is merged or removed. */
    @PostMapping("/{id}/flags/review")
    public CaseService.Detail reviewFlag(@PathVariable long id, @Valid @RequestBody FlagReviewInput input, HttpServletRequest request) {
        cases.get(id);
        duplicates.review(id, input.sha256(), input.otherCaseId(), input.note(), user(request));
        return cases.get(id);
    }

    private static String user(HttpServletRequest request) {
        return (String) request.getAttribute(AuthController.EMAIL_ATTRIBUTE);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> badRequest(IllegalArgumentException error) {
        return Map.of("error", error.getMessage());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> statusError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode())
            .body(Map.of("error", error.getReason() == null ? "Não foi possível concluir a operação." : error.getReason()));
    }
}
