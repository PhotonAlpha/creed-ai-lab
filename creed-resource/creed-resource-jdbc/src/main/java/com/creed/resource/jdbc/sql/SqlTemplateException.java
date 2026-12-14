package com.creed.resource.jdbc.sql;

/** A SQL template could not be loaded or rendered - a bug in the template or in the parameters it was given. */
public class SqlTemplateException extends RuntimeException {

    public SqlTemplateException(String message, Throwable cause) {
        super(message, cause);
    }

    public SqlTemplateException(String message) {
        super(message);
    }
}
