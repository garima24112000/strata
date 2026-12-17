package io.github.garima24112000.strata.protocol;

import java.lang.reflect.AnnotatedElement;
import java.time.Duration;
import java.util.Optional;
import net.jqwik.api.lifecycle.AroundPropertyHook;
import net.jqwik.api.lifecycle.PropagationMode;
import net.jqwik.api.lifecycle.PropertyExecutionResult;
import net.jqwik.api.lifecycle.PropertyExecutor;
import net.jqwik.api.lifecycle.PropertyLifecycleContext;

/**
 * Applies to every jqwik property in this module (registered through
 * {@code META-INF/services/net.jqwik.api.lifecycle.LifecycleHook}):
 *
 * <ul>
 *   <li>Replay: if the system property {@value #SEED_PROPERTY} is set (Gradle passes
 *       {@code -PjqwikSeed=...} through), every property runs with that seed instead of a new one.
 *   <li>On failure, the message names the seed and the exact command that replays it.
 *   <li>Time limit: a property that passes but takes longer than {@link #PER_PROPERTY} fails. Endless
 *       loops are caught per try by {@link TryTimeLimit}.
 * </ul>
 */
public final class PropertyLimitsHook implements AroundPropertyHook {
    static final String SEED_PROPERTY = "strata.jqwik.seed";
    static final Duration PER_PROPERTY = Duration.ofMinutes(5);

    @Override
    public PropagationMode propagateTo() {
        return PropagationMode.ALL_DESCENDANTS;
    }

    @Override
    public boolean appliesTo(Optional<AnnotatedElement> element) {
        return true;
    }

    @Override
    public PropertyExecutionResult aroundProperty(PropertyLifecycleContext context, PropertyExecutor property) {
        String fixedSeed = System.getProperty(SEED_PROPERTY, "").trim();
        if (!fixedSeed.isEmpty()) {
            context.attributes().setSeed(fixedSeed);
        }
        TryTimeLimit.reset();
        long start = System.nanoTime();
        PropertyExecutionResult result = property.execute();
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        String name = context.containerClass().getName() + "." + context.targetMethod().getName();
        if (result.status() == PropertyExecutionResult.Status.FAILED) {
            String seed = result.seed().orElse("(none)");
            Throwable cause = result.throwable().orElse(null);
            String message = name + " failed with seed " + seed + "\n"
                    + "  replay: ./gradlew :protocol:test --tests '" + name + "' -PjqwikSeed=" + seed + "\n"
                    + "  original sample: " + result.originalSample().map(s -> String.valueOf(s.parameters())).orElse("(none)")
                    + "\n  " + (cause == null ? "" : cause);
            return result.mapToFailed(new AssertionError(message, cause));
        }
        if (result.status() == PropertyExecutionResult.Status.SUCCESSFUL && took.compareTo(PER_PROPERTY) > 0) {
            return result.mapToFailed(name + ": " + TryTimeLimit.MARKER + ": the property took " + took.toSeconds()
                    + " s; the limit is " + PER_PROPERTY.toSeconds() + " s");
        }
        return result;
    }
}
