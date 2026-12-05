package com.williamcallahan.javachat.support;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Searches exception cause chains so request boundaries can classify wrapped provider failures. */
public final class FailureCauseChain {

    private FailureCauseChain() {}

    /**
     * Finds the first failure of the requested type, starting at the given failure, without revisiting identity cycles.
     *
     * @param failure exception received by an outer request boundary
     * @param failureType type to look for along the cause chain
     * @return the first matching failure, or empty when the chain holds none
     */
    public static <T extends Throwable> Optional<T> find(Throwable failure, Class<T> failureType) {
        Objects.requireNonNull(failureType, "failureType");
        Set<Throwable> inspectedFailures = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable currentFailure = failure;
        while (currentFailure != null && inspectedFailures.add(currentFailure)) {
            if (failureType.isInstance(currentFailure)) {
                return Optional.of(failureType.cast(currentFailure));
            }
            currentFailure = currentFailure.getCause();
        }
        return Optional.empty();
    }
}
