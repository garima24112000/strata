package io.github.garima24112000.strata.protocol;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/**
 * TEMPORARY (step 1.1): proves that the jqwik engine runs in this build. It tests no Strata code.
 * Step 1.3 replaces it with real protocol properties.
 */
class TemporaryJqwikSmokeProperties {

    @Property
    boolean reversingAStringTwiceGivesItBack(@ForAll String s) {
        return new StringBuilder(s).reverse().reverse().toString().equals(s);
    }

    /** PLANTED FAILURE (step 1.1): proves CI goes red on a failing property. Reverted next. */
    @Property
    boolean plantedFailureEveryIntIsEven(@ForAll int n) {
        return n % 2 == 0;
    }
}
