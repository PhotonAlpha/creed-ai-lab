package com.creed.resource.jdbc.sql;

/**
 * A user's search text as a LIKE pattern. Binding it already prevents injection, but {@code %} and {@code _} in
 * the text would still be wildcards ("50%" matching "500"), so they are escaped with {@code \} - the template writes
 * {@code LIKE :x ESCAPE '\'} (PostgreSQL and H2 alike).
 */
public final class SqlLike {

    private SqlLike() {
    }

    /** {@code null} / blank → {@code null} (no filter); otherwise {@code %text%} with the wildcards escaped. */
    public static String contains(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String escaped = text.strip().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return "%" + escaped + "%";
    }
}
