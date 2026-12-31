package com.java.botgetlog.truecorp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** Exercise the targeted collector's preflight and connection gate without opening a session. */
public final class OneWayRxStateRegression {
    private static final String DAY = "2026-12-31", IP = "192.0.2.1", PEER = "192.0.2.2";
    private static final String HEADER = "version=1\nday=" + DAY + "\n";
    private static final String ROW = IP + "\t1000\t" + PEER + "\t2000\n";
    private static final String SCOPE = "true.daily.lldp.stateFile";
    private static final String START = "PRIMARY_OR_SELECTED";

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    private static void write(Path path, String data) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, data.getBytes(StandardCharsets.UTF_8));
    }

    private static void counter(Path root, String ip, int count, long time) throws IOException {
        write(root.resolve(DAY + "/counts/" + ip + ".properties"),
                "used=" + count + "\nlastAdmittedAt=" + time + "\n");
    }

    private static DailyCollectionBudget budget(Path root) throws IOException {
        return new DailyCollectionBudget(root, 3, Clock.systemUTC());
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("true.collection.day", DAY);
        Path temp = Files.createTempDirectory("rx-state-recheck-");
        Path root = temp.resolve("System_Log/budget");
        Path scope = temp.resolve("batch-state.tsv");
        System.setProperty("true.daily.collection.dir", root.toString());
        counter(root, IP, 1, 1000);
        counter(root, PEER, 1, 2000);
        budget(root).registerDailyOnce(Arrays.asList(IP, PEER), DAY);
        Path marker = root.resolve(DAY + "/lldp-state-retried/" + IP + ".properties");
        Path completed = root.resolve(DAY + "/rx-completed/" + IP + ".properties");
        write(completed.resolveSibling(PEER + ".properties"), "complete=1\n");
        System.setProperty(SCOPE, scope.toString());
        for (String invalid : Arrays.asList(HEADER.replace(DAY, "2026-12-30") + ROW,
                HEADER + ROW + ROW, HEADER + ROW.replace(PEER, IP), HEADER + ROW.replace(IP, "192.0.2.999"),
                HEADER + ROW.replace("1000", "0"), HEADER + ROW.replace("1000", "2000"),
                HEADER + ROW.replace("1000", "3000"), HEADER + "broken\n")) {
            write(scope, invalid);
            try {
                budget(root);
                throw new AssertionError("Invalid state scope accepted");
            } catch (IOException expected) { }
        }
        write(scope, HEADER + ROW);
        DailyCollectionBudget.activate();
        DailyCollectionBudget selected = DailyCollectionBudget.active();
        String set = "HW-LLDP-Link_OPTIC", node = "CPE-TEST0134", prompt = "<" + node + ">";
        Path log = temp.resolve("Total_Log/[2]" + IP + "_" + node + "_" + set + "_" + DAY + ".txt");
        write(log, prompt + "screen-length 0 temporary\n" + prompt + "display lldp neighbor\nNeighbor data\n"
                + prompt + "display version\nHuawei YunShan OS\n" + prompt + "quit\n");
        try (XSSFWorkbook book = new XSSFWorkbook()) {
            Sheet devices = book.createSheet("deviceList_TRUE");
            devices.createRow(0);
            Row row = devices.createRow(1);
            row.createCell(0).setCellValue("Y");
            row.createCell(2).setCellValue(node);
            row.createCell(3).setCellValue(IP);
            row.createCell(4).setCellValue(set);
            Sheet commands = book.createSheet("cmdSet");
            String[] values = {set, "screen-length 0 temporary", "display lldp neighbor", "display version", "quit"};
            for (int i = 0; i < values.length; i++) commands.createRow(i).createCell(0).setCellValue(values[i]);
            String[] flags = {"--auto-link-optical", "--link-optical-sites=#2"};
            TrueLinkOpticalAutoMode.Selection queue = BotGetLog_TrueCorp.applyDailyBudgetWithWorkbookCache(
                    TrueLinkOpticalAutoMode.resolveSelection(flags, devices), devices);
            check(queue.getSiteCount() == 1 && Files.exists(completed), "validate and select completed Rx target");
        }
        Files.move(log, temp.resolve("archived.txt"));
        check(DailyCollectionBudget.canCollect(IP) && !selected.available(PEER), "only the older IP passes after archive");
        check(selected.reservePairs(Collections.singletonList(new String[] {IP, PEER}),
                new HashSet<>(Arrays.asList(IP, PEER))).size() == 2, "pair rules still apply");
        for (String reason : Arrays.asList("CPU", "NETWORK_RETRY_R1", "INCOMPLETE_RETRY", "BACKGROUND_RETRY"))
            check(!selected.start(IP, reason), "exception cannot be used by " + reason);
        for (String changed : Arrays.asList(IP, PEER)) {
            counter(root, changed, 2, 3000);
            check(!selected.available(IP) && !selected.start(IP, START), "admission changed for " + changed);
            counter(root, changed, 1, changed.equals(IP) ? 1000 : 2000);
        }
        counter(root, IP, 3, 1000);
        check(!selected.available(IP) && !selected.start(IP, START), "per-IP cap is unchanged");
        counter(root, IP, 1, 1000);
        System.setProperty("true.daily.unique.limit", "1");
        write(root.resolve(DAY + "/unique-node-admissions.tsv"), HEADER + "limit=1\n" + PEER + "\tBASE\n");
        DailyCollectionBudget capped = budget(root);
        check(!capped.available(IP) && !capped.start(IP, START), "distinct-IP policy remains independent");
        System.clearProperty("true.daily.unique.limit");
        check(!Files.exists(marker) && selected.used(IP) == 1, "no check or denial spends the exception");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> a = pool.submit(() -> selected.start(IP, START));
            Future<Boolean> b = pool.submit(() -> budget(root).start(IP, START));
            check(a.get() ^ b.get(), "concurrent collectors share one admission");
        } finally {
            pool.shutdown();
        }
        check(Files.exists(marker) && Files.exists(completed) && selected.used(IP) == 2
                && selected.used(PEER) == 1, "only the requested IP is charged once");
        check(!selected.start(IP, "NETWORK_RETRY_R1"), "failed connection cannot spend another attempt");
        counter(root, IP, 1, 1000);
        check(!budget(root).available(IP) && !budget(root).start(IP, START), "even a replay with matching stamps is blocked");
        System.clearProperty(SCOPE);
        check(!budget(root).available(IP), "Rx protection remains in later ordinary batches");
        System.out.println("PASS OneWayRxStateRegression");
    }
}
