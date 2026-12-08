package com.creed.legacy;

import org.junit.Test;
import org.springframework.http.ResponseEntity;

import static org.junit.Assert.assertEquals;

public class OrderControllerTest {

    @Test
    public void statusOfReadsTheNumericStatus() {
        assertEquals(201, OrderController.statusOf(ResponseEntity.status(201).build()));
    }
}
