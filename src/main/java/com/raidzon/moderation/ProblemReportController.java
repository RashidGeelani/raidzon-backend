package com.raidzon.moderation;

import com.raidzon.identity.dto.AuthIdentity;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** "Report a problem" for signed-in people, and the admin list. All routes require sign-in. */
@RestController @Profile("postgres") @RequestMapping("/api/v1")
public class ProblemReportController {
    private final ProblemReportRepository reports;
    private final AdminAccess admins;
    public ProblemReportController(ProblemReportRepository reports, AdminAccess admins) { this.reports = reports; this.admins = admins; }

    @PostMapping("/account/problem-reports")
    public Map<String, Boolean> send(@RequestBody ProblemReport.Input input, @RequestAttribute("identity") AuthIdentity actor) {
        if (input == null || input.id() == null) throw new IllegalArgumentException("Invalid report.");
        if (input.category() == null || !ProblemReport.CATEGORIES.contains(input.category())) throw new IllegalArgumentException("Choose what the problem is about.");
        String message = ModerationController.text(plain(input.message()), ProblemReport.MAX_MESSAGE, "Message");
        if (message == null) throw new IllegalArgumentException("Tell us what happened.");
        // Only the path: a query string could hold a token or a search.
        String page = input.page() == null ? null : input.page().replaceAll("[?#].*", "");
        reports.add(new ProblemReport.Input(input.id(), input.category(), message, input.matchId(),
            ModerationController.text(input.appVersion(), 60, "App version"), ModerationController.text(page, 200, "Page"),
            ModerationController.text(input.platform(), 100, "Browser")), actor.accountId());
        return Map.of("received", true);
    }

    @GetMapping("/admin/problem-reports")
    public List<ProblemReport> list(@RequestParam(defaultValue = "OPEN") String status, @RequestAttribute("identity") AuthIdentity actor) {
        admins.require(actor.accountId());
        if (!List.of("OPEN", "CLOSED").contains(status)) throw new IllegalArgumentException("Choose open or closed reports.");
        return reports.list(status, null);
    }
    @PostMapping("/admin/problem-reports/{id}/close")
    public ProblemReport close(@PathVariable UUID id, @RequestBody ProblemReport.CloseInput input, @RequestAttribute("identity") AuthIdentity actor) {
        admins.require(actor.accountId());
        return reports.close(id, actor.accountId(), ModerationController.text(plain(input == null ? null : input.reply()), ProblemReport.MAX_REPLY, "Reply"));
    }
    /** Pasted text: Windows line ends and tabs are fine, not an error. */
    private static String plain(String value) { return value == null ? null : value.replace("\r\n", "\n").replace('\t', ' '); }
}
