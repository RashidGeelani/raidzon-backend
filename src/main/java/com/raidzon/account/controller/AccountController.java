package com.raidzon.account.controller;

import com.raidzon.account.dto.AccountDashboard;
import com.raidzon.account.service.AccountDeletion;
import com.raidzon.account.service.AccountService;
import com.raidzon.identity.dto.AuthIdentity;
import com.raidzon.identity.service.AuthFailure;
import com.raidzon.identity.service.AuthService;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("postgres") @RequestMapping("/api/v1/account")
public class AccountController {
    /** Deletion attempts per account per hour (each needs a fresh code anyway). */
    static final int DELETES_PER_ACCOUNT_HOUR = 5;
    private final AccountService accounts;
    private final AccountDeletion deletion;
    private final AuthService auth;
    public AccountController(AccountService accounts, AccountDeletion deletion, AuthService auth) { this.accounts=accounts; this.deletion=deletion; this.auth=auth; }

    public record DeleteInput(String verificationToken) {}
    /**
     * Deletes the signed-in account after a fresh phone verification on this device (body: {"verificationToken": proof}).
     * The attempt is counted before the deletion runs, so refused attempts count too.
     */
    @PostMapping("/delete")
    public AccountDeletion.Result delete(@RequestAttribute("identity") AuthIdentity identity, @RequestAttribute("authToken") String token,
                                         @RequestBody DeleteInput input) {
        if (!auth.allow("account-delete", identity.accountId().toString(), DELETES_PER_ACCOUNT_HOUR))
            throw new AuthFailure(429, "RATE_LIMITED", "Too many attempts. Wait an hour and try again.");
        var result = deletion.delete(identity, token, input == null ? null : input.verificationToken());
        auth.forgetVerifiedTokens(); // the server's short sign-in cache must not keep the deleted account alive
        return result;
    }
    @GetMapping("/dashboard")
    public AccountDashboard dashboard(@RequestAttribute("identity") AuthIdentity identity) {
        return accounts.dashboard(identity);
    }
    /** Matches the signed-in player played in, newest first, 20 at a time (before: nextBefore of the previous page). */
    @GetMapping("/played-matches")
    public com.raidzon.account.dto.PlayedMatches playedMatches(@RequestAttribute("identity") AuthIdentity identity,
                                                               @RequestParam(required = false) java.util.UUID before) {
        return accounts.playedMatches(identity, before);
    }
    @PostMapping("/player-profile")
    public AccountDashboard edit(@RequestAttribute("identity") AuthIdentity identity,
                                 @RequestAttribute("authToken") String token,
                                 @RequestBody com.raidzon.account.dto.EditPlayerProfile input) {
        accounts.edit(identity, token, input);
        return accounts.dashboard(identity);
    }
}
