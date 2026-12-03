package com.creed.legacy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;

/** javax.annotation: jakarta.annotation from Boot 3 on. */
@Service
public class AuditService {

    private static final Logger LOG = LoggerFactory.getLogger(AuditService.class);

    private boolean ready;

    @PostConstruct
    void init() {
        ready = true;
        LOG.info("audit ready");
    }

    public boolean isReady() {
        return ready;
    }
}
