package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import com.java.botgetlog.dtac.SSH_Multi.CredentialValidationResult;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** One login check at a time until a pending node confirms the supplied account. */
final class DtacRingLogin {
    private final Map<String, CredentialValidationResult> deferred = new HashMap<>();
    private boolean verified;
    private volatile boolean rejected;
    static final CredentialValidationResult SKIPPED =
            new CredentialValidationResult(false, false, "Login rejected on another pending device");

    // A failed startup check counts as that node's first network attempt. Only
    // the normal bounded network queue may try it again.
    CredentialValidationResult prepare(List<DeviceTask> pending, int limit,
            Function<String, CredentialValidationResult> check) {
        int count = Math.min(limit, pending.size());
        for (int i = 0; i < count && !BotGetLog_DTAC.isStopRequested(); i++) {
            String ip = pending.get(i).ip;
            BotGetLog_DTAC.ringProgress = "LLDP Auto login " + (i + 1) + " / " + count
                    + "  |  Unreachable " + deferred.size();
            CredentialValidationResult result = check.apply(ip);
            if (result.authFailure) return result;
            if (result.success) {
                verified = true;
                return result;
            }
            deferred.put(ip, result);
            System.out.println("[RING] " + ip + " unavailable, deferred to network retries. " + result.message);
        }
        return null;
    }

    // Called for both primary work and retries. Only null permits collection.
    // If all startup candidates were down, never fan out an unverified password.
    synchronized CredentialValidationResult beforeCollection(String ip,
            Function<String, CredentialValidationResult> check) {
        if (rejected || BotGetLog_DTAC.isStopRequested()) return SKIPPED;
        CredentialValidationResult initial = deferred.remove(ip);
        if (initial != null) return initial;
        if (verified) return null;
        CredentialValidationResult result = check.apply(ip);
        if (result.authFailure) rejected = true;
        if (!result.success) return result;
        verified = true;
        return null;
    }

    boolean rejected() { return rejected; }
}
