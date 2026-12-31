// SPDX-License-Identifier: Apache-2.0
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.internal.TextListener;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.manipulation.Filter;

/**
 * JUnitCore's console run plus the counts it leaves out: it prints a dot and "OK (n tests)" for a case given up by
 * an unmet assumption. tools/validation_support.py reads the last line; anything short of all cases passed exits 1.
 * Every host suite uses it, compiled in memory by the JDK: java -cp CLASSES;JUNIT;HAMCREST HostJUnit.java TestClass...
 *
 * -Dhost.shards=N, with this file as -Dhost.runner, spreads the cases over N JVMs, each with its own process-wide
 * doubles, and prints one console for them all. A suite that mostly waits on real delays then lasts as long as its
 * slowest share.
 */
public final class HostJUnit {
    private static final Pattern CASES =
        Pattern.compile("(?m)^Host cases: run=(\\d+) failed=(\\d+) ignored=(\\d+) assumption-unmet=(\\d+)\\s*$");

    public static void main(String[] names) throws Exception {
        if (names.length == 0) throw new IllegalArgumentException("Name at least one test class");
        int shards = Integer.getInteger("host.shards", 1);
        Integer shard = Integer.getInteger("host.shard");
        if (shards > 1 && shard == null) System.exit(runShards(shards, names));
        Class<?>[] tests = new Class<?>[names.length];
        for (int index = 0; index < names.length; index++) tests[index] = Class.forName(names[index]);
        JUnitCore core = new JUnitCore();
        System.out.println("JUnit version " + core.getVersion());
        core.addListener(new TextListener(System.out));
        Request request = Request.classes(tests);
        // JUnit fails a filter that keeps nothing: a short suite leaves shares without a case.
        if (shard != null && !share(shard, shards).shouldRun(request.getRunner().getDescription()))
            System.exit(report(0, 0, 0, 0));
        Result result = core.run(shard == null ? request : request.filterWith(share(shard, shards)));
        System.exit(report(result.getRunCount(), result.getFailureCount(), result.getIgnoreCount(),
            result.getAssumptionFailureCount()));
    }

    private static int report(int run, int failed, int ignored, int unmet) {
        System.out.printf(Locale.ROOT, "Host cases: run=%d failed=%d ignored=%d assumption-unmet=%d%n", run, failed,
            ignored, unmet);
        return failed + ignored + unmet == 0 ? 0 : 1;
    }

    /** Every case belongs to exactly one share, whatever order JUnit lists them in. */
    private static Filter share(int shard, int shards) {
        return new Filter() {
            @Override public boolean shouldRun(Description test) {
                return test.isTest() ? Math.floorMod(test.getDisplayName().hashCode(), shards) == shard
                    : test.getChildren().stream().anyMatch(this::shouldRun);
            }
            @Override public String describe() { return "share " + shard + " of " + shards; }
        };
    }

    private static int runShards(int shards, String[] names) throws Exception {
        long started = System.nanoTime();
        List<Process> processes = new ArrayList<>();
        List<CompletableFuture<String>> consoles = new ArrayList<>();
        for (int shard = 0; shard < shards; shard++) {
            List<String> command = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElseThrow(),
                "-Dhost.shards=" + shards, "-Dhost.shard=" + shard, "-cp", System.getProperty("java.class.path"),
                System.getProperty("host.runner")));
            command.addAll(List.of(names));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            processes.add(process);
            consoles.add(CompletableFuture.supplyAsync(() -> read(process), task -> new Thread(task).start()));
        }
        int[] counts = new int[4];
        int broken = 0;
        StringBuilder failures = new StringBuilder();
        System.out.println("JUnit version " + new JUnitCore().getVersion());
        for (int shard = 0; shard < shards; shard++) {
            String console = consoles.get(shard).join();
            Matcher cases = CASES.matcher(console);
            boolean counted = cases.find();
            if (counted) for (int count = 0; count < 4; count++) counts[count] += Integer.parseInt(cases.group(count + 1));
            if (processes.get(shard).waitFor() == 0 && counted) System.out.print(".".repeat(Integer.parseInt(cases.group(1))));
            else { broken++; failures.append("Share ").append(shard).append(" of ").append(shards).append(":\n").append(console); }
        }
        System.out.printf(Locale.ROOT, "%nTime: %.3f%n%n", (System.nanoTime() - started) / 1e9);
        System.out.print(broken == 0 ? "OK (" + counts[0] + " tests)\n\n"
            : failures + "Tests run: " + counts[0] + ",  Failures: " + counts[1] + "\n\n");
        return Math.max(report(counts[0], counts[1], counts[2], counts[3]), Math.min(broken, 1));
    }

    private static String read(Process process) {
        try (var input = process.getInputStream()) { return new String(input.readAllBytes()); }
        catch (java.io.IOException error) { return error.toString(); }
    }
}
