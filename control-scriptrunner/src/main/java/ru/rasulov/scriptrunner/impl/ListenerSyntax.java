package ru.rasulov.scriptrunner.impl;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Grammar check of Groovy code by the parser of the ScriptRunner plugin. Only {@code SourceUnit} is used: it builds no
 * class and runs no AST transformation, so nothing from the code is loaded or executed. It checks no class names,
 * methods or types. Parser exceptions carry code fragments and never leave this class.
 */
final class ListenerSyntax {
    /** Where the parser stopped; both are {@code null} if it did not say. */
    record Problem(Integer line, Integer column) { }

    private final Method create, parse, completePhase, nextPhase, convert;
    private final Method errorCollector, hasErrors, syntaxError, errorLine, errorColumn;

    ListenerSyntax(Class<?> sourceUnit) throws NoSuchMethodException {
        create = sourceUnit.getMethod("create", String.class, String.class);
        if (!Modifier.isStatic(create.getModifiers())) throw new NoSuchMethodException();
        BehaviourSource.requireSubtype(sourceUnit, create.getReturnType());
        parse = method(sourceUnit, "parse", void.class);
        completePhase = method(sourceUnit, "completePhase", void.class);
        nextPhase = method(sourceUnit, "nextPhase", void.class);
        convert = method(sourceUnit, "convert", void.class);
        errorCollector = method(sourceUnit, "getErrorCollector", Object.class);
        Class<?> collector = errorCollector.getReturnType();
        hasErrors = method(collector, "hasErrors", boolean.class);
        syntaxError = method(collector, "getSyntaxError", Exception.class, int.class);
        errorLine = method(syntaxError.getReturnType(), "getLine", int.class);
        errorColumn = method(syntaxError.getReturnType(), "getStartColumn", int.class);
    }

    private static Method method(Class<?> owner, String name, Class<?> result, Class<?>... params)
            throws NoSuchMethodException {
        return BehaviourSource.instanceMethod(owner, name, result, params);
    }

    /** {@code null} if the code parses. */
    Problem check(String code) {
        try {
            Object unit = create.invoke(null, "ControlListener", code);
            boolean failed = false;
            try {
                parse.invoke(unit);
                completePhase.invoke(unit);
                nextPhase.invoke(unit);
                convert.invoke(unit);
                completePhase.invoke(unit);
            } catch (InvocationTargetException rejected) {
                Throwable cause = rejected.getCause();
                // Deeply nested code overflows the parser: refuse it. Other JVM errors are not about the code.
                if (cause instanceof LinkageError || cause instanceof VirtualMachineError && !(cause instanceof StackOverflowError)) {
                    throw unavailable();
                }
                failed = true;
            }
            Object errors = errorCollector.invoke(unit);
            if ((boolean) hasErrors.invoke(errors)) return position(errors);
            return failed ? new Problem(null, null) : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError broken) {
            throw unavailable();
        }
    }

    private Problem position(Object errors) throws ReflectiveOperationException {
        Object first = syntaxError.invoke(errors, 0);
        if (first == null) return new Problem(null, null);
        int line = (int) errorLine.invoke(first);
        int column = (int) errorColumn.invoke(first);
        return new Problem(line > 0 ? line : null, column > 0 ? column : null);
    }

    private static RuntimeException unavailable() {
        return new BehaviourSource.SourceFailure("The ScriptRunner Groovy parser could not check the code.");
    }
}
