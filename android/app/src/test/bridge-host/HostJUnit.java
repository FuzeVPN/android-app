// SPDX-License-Identifier: Apache-2.0
import java.util.Locale;
import org.junit.internal.TextListener;
import org.junit.runner.JUnitCore;
import org.junit.runner.Result;

/**
 * JUnitCore's console run plus the counts it leaves out: it prints a dot and "OK (n tests)" for a case given up by
 * an unmet assumption. tools/validation_support.py reads the last line; anything short of all cases passed exits 1.
 * Every host suite uses it, compiled in memory by the JDK: java -cp CLASSES;JUNIT;HAMCREST HostJUnit.java TestClass...
 */
public final class HostJUnit {
    public static void main(String[] names) throws ClassNotFoundException {
        if (names.length == 0) throw new IllegalArgumentException("Name at least one test class");
        Class<?>[] tests = new Class<?>[names.length];
        for (int index = 0; index < names.length; index++) tests[index] = Class.forName(names[index]);
        JUnitCore core = new JUnitCore();
        System.out.println("JUnit version " + core.getVersion());
        core.addListener(new TextListener(System.out));
        Result result = core.run(tests);
        System.out.printf(Locale.ROOT, "Host cases: run=%d failed=%d ignored=%d assumption-unmet=%d%n",
            result.getRunCount(), result.getFailureCount(), result.getIgnoreCount(), result.getAssumptionFailureCount());
        boolean complete = result.wasSuccessful() && result.getIgnoreCount() == 0 && result.getAssumptionFailureCount() == 0;
        System.exit(complete ? 0 : 1);
    }
}
