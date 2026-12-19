package ch.orenta.maintainer;

import java.util.function.Function;

/** Reads values of the installation that have no default in code (R68). */
final class RequiredEnv {

    private RequiredEnv() {
    }

    /** The value of the environment variable; fails with a message naming the variable, never the value. */
    static String get(String name) {
        return get(name, System::getenv);
    }

    static String get(String name, Function<String, String> lookup) {
        String value = lookup.apply(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("required environment variable " + name + " is missing or blank");
        }
        return value;
    }
}
