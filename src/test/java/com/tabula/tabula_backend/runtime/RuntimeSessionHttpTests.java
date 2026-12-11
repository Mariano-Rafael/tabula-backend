package com.tabula.tabula_backend.runtime;

import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.identity.model.AccountUser;
import com.tabula.tabula_backend.identity.repository.UserRepository;
import com.tabula.tabula_backend.runtime.service.RuntimeSessionService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
class RuntimeSessionHttpTests {
    @Autowired WebApplicationContext context;
    @Autowired UserRepository users;
    @MockitoBean RuntimeSessionService service;
    MockMvc mvc;
    AccountUser user;
    @BeforeEach void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        user = users.saveAndFlush(new AccountUser("Runtime", UUID.randomUUID() + "@example.invalid", "unused", false));
    }
    @AfterEach void cleanup() { users.deleteById(user.getId()); }
    @Test void requiresSessionAndCsrfAndPreservesCanvasNumericPrecision() throws Exception {
        String project = UUID.randomUUID().toString(), flow = UUID.randomUUID().toString(), version = UUID.randomUUID().toString();
        String id = UUID.randomUUID().toString();
        String body = "{\"flowId\":\"" + flow + "\",\"versionId\":\"" + version + "\",\"revision\":7,\"canvas\":{\"n\":123456789012345678901234567890.123456789}}";
        String url = "/api/v1/projects/" + project + "/runtime-sessions";
        var principal = new AccountPrincipal(user.getId(), user.getAuthVersion());
        var auth = authentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        mvc.perform(get("/api/v1/runtime-sessions/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(post(url).with(auth).contentType("application/json").content(body)).andExpect(status().isForbidden());
        when(service.open(any(), anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new RuntimeSessionService.View(id, project, flow, version, 7, 1, LocalRuntime.Mode.WAITING, List.of(), List.of(), List.of()));
        mvc.perform(post(url).with(auth).with(csrf()).header("Idempotency-Key", "k").contentType("application/json").content(body))
                .andExpect(status().isCreated()).andExpect(header().string("ETag", "\"1\""));
        var canvas = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(service).open(eq(principal), eq(project), eq(flow), eq(version), eq(7L), canvas.capture(), eq("k"));
        assertThat(canvas.getValue()).contains("123456789012345678901234567890.123456789");
    }
}
