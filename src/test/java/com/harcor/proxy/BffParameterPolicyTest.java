package com.harcor.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class BffParameterPolicyTest {
    private AppBff.BffParameterPolicy policy() {
        return AppBff.BffParameterPolicy.load(Path.of("allowed.json"));
    }

    @Test
    void acceptsAllowlistedValuesAndRepeatableFilters() {
        assertNull(policy().validate("q=hello&start=0&rows=10&fq=type%3Abook&fq=year%3A2026"));
    }

    @Test
    void loadsCorsSettingsFromAllowedJson() {
        App.CorsSettings cors = policy().cors;
        assertTrue(cors.enabled);
        assertEquals("*", cors.allowOrigin);
        assertEquals("GET,POST,DELETE,OPTIONS", cors.allowMethods);
        assertEquals("*", cors.allowHeaders);
        assertNull(cors.exposeHeaders);
        assertFalse(cors.allowCredentials);
        assertEquals(3600L, cors.maxAge);
    }

    @Test
    void loadsAllowedHttpMethodsFromAllowedJson() {
        assertEquals(List.of("GET", "POST", "DELETE", "OPTIONS"), policy().allowedMethods);
    }

    @Test
    void rejectsUnknownParameters() {
        assertNotNull(policy().validate("q=hello&debug=true"));
    }

    @Test
    void rejectsDuplicateScalarParameters() {
        assertNotNull(policy().validate("q=first&q=second"));
    }

    @Test
    void rejectsInvalidPagingValues() {
        assertNotNull(policy().validate("start=-1"));
        assertNotNull(policy().validate("rows=abc"));
        assertNotNull(policy().validate("rows=2147483648"));
    }

    @Test
    void checksSolrFacetTypesRangesAndWriterValues() {
        assertNull(policy().validate("facet=true&facet.limit=1000&facet.mincount=0"
                + "&facet.offset=10000&facet.sort=count&wt=json"));
        assertNotNull(policy().validate("facet=maybe"));
        assertNotNull(policy().validate("facet.limit=1001"));
        assertNotNull(policy().validate("facet.offset=10001"));
        assertNotNull(policy().validate("facet.sort=random"));
        assertNotNull(policy().validate("wt=unknown"));
    }

    @Test
    void pagingValuesAreClampedBeforeForwarding() {
        App.ParameterPolicy paging = policy().pagingPolicy();
        App.ParameterPolicy.Result result = paging.apply("q=books&start=50000&rows=500");
        assertFalse(result.rejected);
        assertEquals("10000", App.lastValue(App.parseQuery(result.query), "start"));
        assertEquals("100", App.lastValue(App.parseQuery(result.query), "rows"));
    }

    @Test
    void rejectsOversizedQueriesAndTooManyParameters() {
        assertNotNull(policy().validate("q=" + "x".repeat(4095)));
        assertNotNull(policy().validate(String.join("&", java.util.Collections.nCopies(25, "fq=x"))));
    }

    @Test
    void rejectsValuesThatExceedTheLimitOrContainControlCharacters() {
        assertNotNull(policy().validate("q=" + "x".repeat(513)));
        assertNotNull(policy().validate("fq=" + "x".repeat(1025)));
        assertNotNull(policy().validate("q=hello%0Aworld"));
    }

    @Test
    void rejectsMalformedPercentEncoding() {
        assertNotNull(policy().validate("q=%ZZ"));
    }
}
