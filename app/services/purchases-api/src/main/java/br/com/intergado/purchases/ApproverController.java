package br.com.intergado.purchases;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Approval matrix: read from OPERADOR (to record decisions), changed by ADMIN (Role). */
@RestController
@RequestMapping("/api/approvers")
public class ApproverController {
    private final ApproverService approvers;

    public ApproverController(ApproverService approvers) {
        this.approvers = approvers;
    }

    @GetMapping
    public List<ApproverService.Approver> list() {
        return approvers.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApproverService.Approver create(@RequestBody ApproverService.Input input, HttpServletRequest request) {
        return approvers.save(null, input, (String) request.getAttribute(AuthController.EMAIL_ATTRIBUTE));
    }

    @PutMapping("/{id}")
    public ApproverService.Approver update(@PathVariable long id, @RequestBody ApproverService.Input input, HttpServletRequest request) {
        return approvers.save(id, input, (String) request.getAttribute(AuthController.EMAIL_ATTRIBUTE));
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
