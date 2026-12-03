package org.jbax.testguards;

import org.testng.*;

import java.util.*;

/// Fails the TestNG suite when any test is skipped at runtime.
public class FailOnSkippedTestsListener implements ISuiteListener {

	@Override
	public void onFinish(ISuite suite) {
		List<String> skipped = new ArrayList<>();
		for (ISuiteResult result : suite.getResults().values()) {
			ITestContext context = result.getTestContext();
			for (ITestResult testResult : context.getSkippedTests().getAllResults()) {
				String target = testResult.getTestClass().getName() + "#" + testResult.getMethod().getMethodName();
				Throwable cause = testResult.getThrowable();
				if (cause != null) {
					skipped.add(target + " (" + cause.getClass().getSimpleName() + ": " + cause.getMessage() + ")");
				} else {
					skipped.add(target);
				}
			}
		}

		if (!skipped.isEmpty()) {
			Collections.sort(skipped);
			throw new AssertionError("Build failed: " + skipped.size() + " test(s) were skipped:\n  - " + String.join("\n  - ", skipped));
		}
	}
}
