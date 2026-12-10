package com.medreport.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class RejectPutFilterTest {
    @Test
    void rejectsBeforeHandlerAndDoesNotRewriteMethod() throws Exception {
        var filter = new RejectPutFilter();
        for (String method : new String[]{"PUT", "POST"}) {
            var request = new MockHttpServletRequest(method, "/api/medical-data/PATIENT/1");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            filter.doFilter(request, response, chain);
            if ("PUT".equals(method)) {
                assertEquals(405, response.getStatus());
                assertNull(chain.getRequest());
            } else {
                assertSame(request, chain.getRequest());
                assertEquals("POST", request.getMethod());
            }
        }
    }
}
