package com.example.server.service;

import com.example.server.config.UrlImportProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

class UrlImportLimitsTest {
    @Test void physicalHostConcurrencyCannotBeRaisedAboveTwo() {
        UrlImportProperties properties = new UrlImportProperties();
        properties.setHostSlots(3);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }
}
