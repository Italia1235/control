package ru.rasulov.common.impl.tools;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/** Gives tests outside this package the operation status the runner derives from a tool's result, as it derives it. */
public final class DomainStatusProbe {
    private static final ObjectMapper JSON = new ObjectMapper();

    private DomainStatusProbe() { }

    /** The {@code domainStatus} of {@code get_operation} for a tool result object. */
    public static String of(Object result) {
        return OperationRunner.domainStatus(JSON.convertValue(result, Map.class));
    }
}
