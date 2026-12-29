package dev.epi.controlplane;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class BudgetController {

    private final Budgets budgets;
    private final Alerts alerts;
    private final Workspaces workspaces;

    BudgetController(Budgets budgets, Alerts alerts, Workspaces workspaces) {
        this.budgets = budgets;
        this.alerts = alerts;
        this.workspaces = workspaces;
    }

    /** @param workspace null for everything */
    record NewBudget(String workspace, BigDecimal dollars, boolean stops) {}

    record View(String workspace, BigDecimal dollars, boolean stops, BigDecimal spent, int percent, boolean fixed) {}

    record Seen(long newest) {}

    @GetMapping("/v1/budgets")
    List<View> all() {
        return budgets.all().stream().map(each -> new View(each.workspace(), each.dollars(), each.stops(), each.spent(),
                each.percent(), each.fixed())).toList();
    }

    @PutMapping("/v1/budgets")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void put(@RequestBody NewBudget budget) {
        budgets.put(id(budget.workspace()), budget.dollars(), budget.stops());
    }

    @DeleteMapping("/v1/budgets")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@RequestParam(required = false) String workspace) {
        budgets.delete(id(workspace));
    }

    @GetMapping("/v1/alerts")
    List<Alerts.Alert> alerts() {
        return alerts.all();
    }

    @PostMapping("/v1/alerts/seen")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void seen(@RequestBody Seen seen) {
        alerts.markSeen(seen.newest());
    }

    @PostMapping("/v1/alerts/test")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void test() {
        alerts.sendTest();
    }

    private UUID id(String workspace) {
        return workspace == null ? null : workspaces.id(workspace);
    }
}
