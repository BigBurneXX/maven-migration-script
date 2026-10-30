package com.example.fixture;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class HelloTest {
    @Test
    public void greets() {
        assertEquals("Hello Maven", Hello.greet("Maven"));
    }
}
