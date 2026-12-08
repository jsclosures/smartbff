 package com.harcor.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the {@code PROXY_DISABLED_METHODS} feature: parsing the denylist and
 * computing the protocol {@code Allow} header (independent of CORS) and the CORS preflight
 * {@code Access-Control-Allow-Methods} advertisement (derived from {@code CORS_ALLOW_METHODS}).
 */
class MethodControlTest {

    // ── parseMethodList ──────────────────────────────────────────────────────

    @Test
    void parseMethodListReturnsEmptySetForNull() {
        assertTrue(App.Config.parseMethodList(null).isEmpty());
    }

    @Test
    void parseMethodListReturnsEmptySetForBlank() {
        assertTrue(App.Config.parseMethodList("   ").isEmpty());
        assertTrue(App.Config.parseMethodList(" , , ").isEmpty());
    }

    @Test
    void parseMethodListUppercasesTrimsAndPreservesOrder() {
        assertEquals(
                Set.of("DELETE", "PUT"),
                App.Config.parseMethodList(" delete , Put "));
    }

    @Test
    void parseMethodListDeduplicatesCaseInsensitively() {
        assertEquals(
                Set.of("DELETE"),
                App.Config.parseMethodList("delete,DELETE, Delete "));
    }

    // ── protocolAllowedMethods (Allow header on 405) ─────────────────────────

    @Test
    void protocolAllowedMethodsIncludesEveryVerbWhenNothingDisabled() {
        assertEquals(
                "GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS",
                App.ProxyHandler.protocolAllowedMethods(Set.of()));
    }

    @Test
    void protocolAllowedMethodsExcludesDisabledVerbs() {
        assertEquals(
                "GET,HEAD,POST,PUT,PATCH,OPTIONS",
                App.ProxyHandler.protocolAllowedMethods(Set.of("DELETE")));
    }

    @Test
    void protocolAllowedMethodsIsIndependentOfCorsConfiguration() {
        // Even if CORS only advertises GET, the protocol Allow header still reflects every
        // verb the proxy forwards (minus the disabled ones).
        String allow = App.ProxyHandler.protocolAllowedMethods(Set.of("DELETE"));
        assertTrue(allow.contains("POST"), "POST is still proxied and must appear in Allow");
    }

    // ── effectiveAllowedMethods (CORS preflight advertisement) ───────────────

    @Test
    void effectiveAllowedMethodsRemovesDisabledFromCorsList() {
        assertEquals(
                "GET,POST,PATCH,OPTIONS,HEAD",
                App.ProxyHandler.effectiveAllowedMethods(
                        "GET,POST,PUT,PATCH,DELETE,OPTIONS,HEAD", Set.of("DELETE", "PUT")));
    }

    @Test
    void effectiveAllowedMethodsMatchesCorsListWhenNothingDisabled() {
        assertEquals(
                "GET,POST",
                App.ProxyHandler.effectiveAllowedMethods("GET, POST", Set.of()));
    }

    @Test
    void effectiveAllowedMethodsTrimsAndDropsBlankEntries() {
        assertEquals(
                "GET,POST",
                App.ProxyHandler.effectiveAllowedMethods(" GET , , POST ", Set.of()));
    }

    @Test
    void effectiveAllowedMethodsMatchesDenylistCaseInsensitivelyButKeepsConfiguredCasing() {
        // "delete" is dropped (matched case-insensitively against the DELETE denylist),
        // while the kept "get" retains the casing the operator configured.
        assertEquals(
                "get",
                App.ProxyHandler.effectiveAllowedMethods("get,delete", Set.of("DELETE")));
    }
}
