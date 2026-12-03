package org.jbax.testguards;

import org.testng.*;
import org.testng.annotations.*;

import java.lang.reflect.*;

/// Fails immediately when a TestNG package, class, or method is disabled or ignored.
public class ForbidDisabledTestsTransformer implements IAnnotationTransformer {

	@Override
	@SuppressWarnings("rawtypes")
	public void transform(ITestAnnotation annotation, Class testClass, Constructor testConstructor, Method testMethod) {
		Package pkg = testMethod != null
				? testMethod.getDeclaringClass().getPackage()
				: (testClass != null ? testClass.getPackage() : null);
		if (pkg != null && pkg.isAnnotationPresent(Ignore.class)) {
			throw new IllegalStateException("Ignored test packages (@Ignore) are not allowed: " + pkg.getName());
		} else if (testClass != null && testClass.isAnnotationPresent(Ignore.class)) {
			throw new IllegalStateException("Ignored test classes (@Ignore) are not allowed: " + testClass.getName());
		} else if (testMethod != null && testMethod.isAnnotationPresent(Ignore.class)) {
			throw new IllegalStateException("Ignored test methods (@Ignore) are not allowed: " + testMethod.getDeclaringClass().getName() + "#" + testMethod.getName());
		} else if (!annotation.getEnabled()) {
			String name = testMethod != null
					? testMethod.getDeclaringClass().getName() + "#" + testMethod.getName()
					: (testClass != null ? testClass.getName() : "<unknown>");
			throw new IllegalStateException("Disabled tests (@Test(enabled = false)) are not allowed: " + name);
		}
	}
}
