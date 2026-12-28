package dev.epi.controlplane;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Which requests a person approved for each project. A project whose requests differ in any way must ask again. */
@Component
class Approvals {

    static final class ApprovalNeededException extends RuntimeException {

        private final List<String> approvedBefore;

        ApprovalNeededException(List<String> approvedBefore) {
            super("This project's requests need your approval first");
            this.approvedBefore = approvedBefore;
        }

        List<String> approvedBefore() {
            return approvedBefore;
        }
    }

    private final JdbcClient db;

    Approvals(JdbcClient db) {
        this.db = db;
    }

    void approve(String source, List<String> requests) {
        db.sql("""
                insert into approvals (source, requests) values (?, ?)
                on conflict (source) do update set requests = excluded.requests, approved_at = now()
                """)
                .params(source, requests.stream().sorted().toArray(String[]::new))
                .update();
    }

    void check(String source, List<String> requests) {
        if (requests.isEmpty()) {
            return;
        }
        List<String> approved = approved(source);
        if (!approved.equals(requests.stream().sorted().toList())) {
            throw new ApprovalNeededException(approved);
        }
    }

    private List<String> approved(String source) {
        return db.sql("select requests from approvals where source = ?")
                .param(source)
                .query((row, n) -> List.of((String[]) row.getArray(1).getArray()))
                .optional()
                .orElse(List.of());
    }
}
