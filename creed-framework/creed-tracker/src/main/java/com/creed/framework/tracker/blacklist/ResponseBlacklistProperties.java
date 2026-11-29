package com.creed.framework.tracker.blacklist;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code creed.tracker.response-blacklist.*} - headers and cookies that must never leave in a response. Both lists empty
 * (the default) = the filter passes everything through untouched.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "creed.tracker.response-blacklist")
public class ResponseBlacklistProperties {

    private boolean enabled = true;

    /** Response header names, case-insensitive. {@code Set-Cookie} here drops every cookie. */
    private List<String> headers = new ArrayList<>();

    /** Cookie names (case-sensitive, as browsers treat them) whose {@code Set-Cookie} is dropped, e.g. {@code JSESSIONID}. */
    private List<String> cookies = new ArrayList<>();
}
