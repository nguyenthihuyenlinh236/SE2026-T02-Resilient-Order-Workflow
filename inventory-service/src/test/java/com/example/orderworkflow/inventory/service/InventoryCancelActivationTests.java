package com.example.orderworkflow.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class InventoryCancelActivationTests {
    @Test
    void onlyExplicitIsolatedFixtureCanWrite() {
        var env = new MockEnvironment();
        assertThat(InventoryCancelService.fixtureEnabled(env, true)).isFalse();
        env.setActiveProfiles("inventory-cancel-it");
        assertThat(InventoryCancelService.fixtureEnabled(env, false)).isFalse();
        assertThat(InventoryCancelService.fixtureEnabled(env, true)).isTrue();
        for (String profile : new String[]{"dev", "demo", "prod", "production", "test"}) {
            env.setActiveProfiles(profile);
            assertThat(InventoryCancelService.fixtureEnabled(env, true)).isFalse();
            env.setActiveProfiles("inventory-cancel-it", profile);
            assertThat(InventoryCancelService.fixtureEnabled(env, true)).isFalse();
        }
    }
}
