package dev.epi.controlplane;

import dev.epi.controlplane.Approvals.Approval;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/approvals")
class ApprovalController {

    private final Approvals approvals;

    ApprovalController(Approvals approvals) {
        this.approvals = approvals;
    }

    @GetMapping
    List<Approval> all() {
        return approvals.all();
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void withdraw(@RequestParam String source) {
        approvals.withdraw(source);
    }

    /** The caller sends the list that the person saw, so nothing else can be approved by accident. */
    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void approve(@RequestBody Approval approval) {
        if (approval.source() == null || approval.requests() == null) {
            throw new BadRequestException("source and requests are required");
        }
        approvals.approve(approval.source(), approval.requests());
    }
}
