package io.webvisitor.mocktarget;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import io.webvisitor.mocktarget.api.AdminFaultController;
import io.webvisitor.mocktarget.api.MockTargetController;
import io.webvisitor.mocktarget.state.FaultState;
import org.springframework.http.ResponseEntity;

@SpringBootTest

class MockTargetControllerTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private FaultState faultState;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        faultState.reset();
        this.mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    void eventsSwitchesBetweenV1AndV2Layouts() throws Exception {
        mockMvc.perform(get("/events"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("class=\"events-list\"")))
                .andExpect(content().string(containsString("data-event-id=\"evt-101\"")));

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layoutVersion\":\"v2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.layoutVersion").value("v2"));

        mockMvc.perform(get("/events"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"catalog-v2\"")))
                .andExpect(content().string(containsString("class=\"show-item\"")));
    }

    @Test
    void seatsSupportsPaginationAndRejectsUnknownIdsOrCursors() throws Exception {
        mockMvc.perform(get("/api/events/evt-101/seats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.has_next_page").value(true))
                .andExpect(jsonPath("$.next_cursor").value("page-2"))
                .andExpect(jsonPath("$.seats[0].available").value(5));

        mockMvc.perform(get("/api/events/evt-101/seats").param("cursor", "page-2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.has_next_page").value(false))
                .andExpect(jsonPath("$.next_cursor").value(""));

        mockMvc.perform(get("/api/events/evt-101/seats").param("cursor", "bad"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/events/evt-999/seats"))
                .andExpect(status().isNotFound());
    }

    @Test
    void vipCheckIsDeterministicAndReflectsFaultStateToggle() throws Exception {
        MvcResult first = mockMvc.perform(get("/api/events/evt-101/vip-reserve-check"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vip_available").value(true))
                .andExpect(jsonPath("$.sector").value("VIP"))
                .andExpect(jsonPath("$.revision").doesNotExist())
                .andReturn();
        MvcResult second = mockMvc.perform(get("/api/events/evt-101/vip-reserve-check"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(first.getResponse().getContentAsString(), second.getResponse().getContentAsString());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"incrementNewsRevision\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newsRevision").value(2));

        MvcResult afterNewsBump = mockMvc.perform(get("/api/events/evt-101/vip-reserve-check"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(first.getResponse().getContentAsString(), afterNewsBump.getResponse().getContentAsString());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"vipAvailable\":false}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/events/evt-101/vip-reserve-check"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vip_available").value(false));
    }

    @Test
    void newsIsDeterministicUntilRevisionIncrements() throws Exception {
        MvcResult first = mockMvc.perform(get("/news")).andExpect(status().isOk()).andReturn();
        MvcResult second = mockMvc.perform(get("/news")).andExpect(status().isOk()).andReturn();
        assertEquals(first.getResponse().getContentAsString(), second.getResponse().getContentAsString());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"incrementNewsRevision\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.newsRevision").value(2));

        MvcResult updated = mockMvc.perform(get("/news")).andExpect(status().isOk()).andReturn();
        String updatedHtml = updated.getResponse().getContentAsString();
        assertNotEquals(first.getResponse().getContentAsString(), updatedHtml);
        org.junit.jupiter.api.Assertions.assertTrue(updatedHtml.contains("news-rev-2"));
    }

    @Test
    void faultInjectionSupportsScopedHttpStatusCaptchaAndReset() throws Exception {
        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"injectStatus\":429,\"faultPathPrefix\":\"/api/\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/events")).andExpect(status().isOk());
        mockMvc.perform(get("/api/events/evt-101/seats")).andExpect(status().isTooManyRequests());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"clearInjectStatus\":true,\"clearFaultPathPrefix\":true,\"captchaEnabled\":true}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/events"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("cf-challenge")));

        mockMvc.perform(get("/api/events/evt-101/seats"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("cf-challenge")));

        mockMvc.perform(post("/admin/reset"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.captchaEnabled").value(false))
                .andExpect(jsonPath("$.layoutVersion").value("v1"));

        mockMvc.perform(get("/events"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("events-list")));
    }

    @Test
    void faultInjectionSupports503DelayAndRejectsInvalidPayloads() throws Exception {
        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"layoutVersion\":\"v99\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        for (int badStatus : new int[]{0, 100, 199, 204, 205, 304, 600, 999}) {
            mockMvc.perform(post("/admin/fault")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"injectStatus\":" + badStatus + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").exists());
        }

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"clearInjectStatus\":true,\"injectStatus\":503}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"clearInjectStatus\":true,\"injectStatus\":204}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        ResponseEntity<MockTargetController.ErrorResponse> nullMsgResponse =
                new AdminFaultController(faultState).handleInvalidRequest(new IllegalArgumentException());
        assertEquals(400, nullMsgResponse.getStatusCode().value());
        assertEquals("Invalid fault update request", nullMsgResponse.getBody().error());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"delayMs\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"delayMs\":10001}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"seatsAvailable\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(post("/admin/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"injectStatus\":503,\"delayMs\":25}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.injectStatus").value(503))
                .andExpect(jsonPath("$.delayMs").value(25));

        mockMvc.perform(get("/events"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void stage15EndpointsReturnDeterministicCatalogRedirectsStaticAndTreeResponses() throws Exception {
        mockMvc.perform(get("/catalog").param("page", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.has_more").value(true))
                .andExpect(jsonPath("$.items[0].id").value("item-1"));
        mockMvc.perform(get("/catalog").param("page", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.has_more").value(false));
        mockMvc.perform(get("/catalog").param("page", "9"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/items/42"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page_type").value("product_detail"))
                .andExpect(jsonPath("$.terminal").value(true));
        mockMvc.perform(get("/redirect/external"))
                .andExpect(status().isFound())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Location", "https://external.invalid/trap"));
        mockMvc.perform(get("/redirect/internal"))
                .andExpect(status().isFound())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Location", "/items/redirected-1"));
        mockMvc.perform(get("/static/banner.png"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.IMAGE_PNG));
        mockMvc.perform(get("/large-blob"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_OCTET_STREAM));
        mockMvc.perform(get("/tree/root"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.children[0]").value("a"))
                .andExpect(jsonPath("$.children[1]").value("b"));
    }
}
