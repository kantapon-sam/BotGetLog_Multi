package com.java.botgetlog.dtac;

import com.java.botgetlog.dtac.BotGetLog_DTAC.DeviceTask;
import com.java.botgetlog.dtac.SSH_Multi.CredentialValidationResult;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Synthetic responses only. No live login or network access. */
public final class DtacRingLoginRegression {
    private static final CredentialValidationResult DOWN =
            new CredentialValidationResult(false, false, "TCP port 22 unreachable (timeout/refused)");
    private static final CredentialValidationResult OK = new CredentialValidationResult(true, false, "OK");
    private static final CredentialValidationResult DENIED = new CredentialValidationResult(false, true, "Auth fail");
    private static final Function<String, CredentialValidationResult> NEVER = ip -> {
        throw new AssertionError("Unexpected validation " + ip);
    };

    public static void main(String[] args) throws Exception {
        List<DeviceTask> tasks = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            tasks.add(new DeviceTask(i, "Ring", "TEST" + i + "-AC-01", "192.0.2." + i, "HW-LLDP-Link_OPTIC",
                    null, null, null, Paths.get("."), null));
        }
        AtomicInteger calls = new AtomicInteger();
        DtacRingLogin mix = new DtacRingLogin();
        check(mix.prepare(tasks, 6, ip -> calls.incrementAndGet() == 1 ? DOWN : OK) == OK, "advance to next");
        check(calls.get() == 2, "stop at first success");
        check(mix.beforeCollection(tasks.get(0).ip, NEVER) == DOWN, "no duplicate primary attempt");
        check(mix.beforeCollection(tasks.get(1).ip, NEVER) == null, "reachable node runs");
        check(mix.beforeCollection(tasks.get(0).ip, NEVER) == null, "retry allowed after validation");

        DtacRingLogin single = new DtacRingLogin();
        check(single.prepare(tasks.subList(0, 1), 6, ip -> DOWN) == null, "no modal on single unreachable node");
        check(single.beforeCollection(tasks.get(0).ip, NEVER) == DOWN, "initial down counts once");
        for (int n = 0; n < BotGetLog_DTAC.networkRerunRoundLimit(); n++) {
            check(single.beforeCollection(tasks.get(0).ip, ip -> DOWN) == DOWN, "offline during bounded retry");
        }

        DtacRingLogin auth = new DtacRingLogin();
        calls.set(0);
        check(auth.prepare(tasks, 6, ip -> calls.incrementAndGet() == 1 ? DOWN : DENIED) == DENIED, "ask on auth failure");
        check(calls.get() == 2, "no further password check");

        for (CredentialValidationResult available : new CredentialValidationResult[]{OK, DENIED}) {
            DtacRingLogin late = new DtacRingLogin();
            calls.set(0);
            check(late.prepare(tasks, 6, ip -> { calls.incrementAndGet(); return DOWN; }) == null, "no prompt on outage");
            check(calls.get() == 6, "bounded startup");
            for (int i = 0; i < 6; i++) {
                check(late.beforeCollection(tasks.get(i).ip, NEVER) == DOWN, "defer offline node");
            }
            ExecutorService workers = Executors.newFixedThreadPool(6);
            try {
                List<Future<CredentialValidationResult>> responses = new ArrayList<>();
                for (DeviceTask task : tasks) {
                    responses.add(workers.submit(() -> late.beforeCollection(task.ip, ip -> {
                        calls.incrementAndGet();
                        return available;
                    })));
                }
                int failures = 0;
                for (Future<CredentialValidationResult> future : responses) {
                    CredentialValidationResult r = future.get(5, TimeUnit.SECONDS);
                    if (r == DENIED) failures++;
                    else check(available == OK ? r == null : r == DtacRingLogin.SKIPPED, "concurrent gate");
                }
                check(failures == (available == OK ? 0 : 1), "only attempted login is marked denied");
                check(calls.get() == 7 && late.rejected() == (available == DENIED), "one check when service returns");
            } finally {
                workers.shutdownNow();
            }
        }
        System.out.println("PASS DTAC LLDP login skip, single outage, retries, recovery and auth rejection");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
