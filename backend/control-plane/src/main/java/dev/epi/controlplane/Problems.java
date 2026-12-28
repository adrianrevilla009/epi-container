package dev.epi.controlplane;

import dev.epi.controlplane.Approvals.ApprovalNeededException;
import dev.epi.schema.InvalidConfigException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Turns refused requests into answers that say why. */
@RestControllerAdvice
class Problems {

    @ExceptionHandler({BadRequestException.class, InvalidConfigException.class})
    ProblemDetail badRequest(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler
    ProblemDetail approvalNeeded(ApprovalNeededException e) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
        problem.setProperty("requests", e.requests());
        problem.setProperty("approvedBefore", e.approvedBefore());
        return problem;
    }
}
