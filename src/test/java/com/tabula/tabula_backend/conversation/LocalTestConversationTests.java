package com.tabula.tabula_backend.conversation;

import com.tabula.tabula_backend.conversation.repository.LocalTestMessageStore;
import com.tabula.tabula_backend.flow.model.Flow;
import com.tabula.tabula_backend.flow.repository.FlowRepository;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.identity.model.AccountUser;
import com.tabula.tabula_backend.identity.repository.UserRepository;
import com.tabula.tabula_backend.portfolio.dto.PortfolioDtos;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import java.util.List;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
class LocalTestConversationTests {
    @Autowired WebApplicationContext context;
    @Autowired UserRepository users;
    @Autowired PortfolioService portfolios;
    @Autowired FlowRepository flows;
    @Autowired JdbcTemplate sql;
    @MockitoBean LocalTestMessageStore messages;
    MockMvc mvc;
    AccountUser owner, outsider;
    String project, flow, portfolioId;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        owner = users.saveAndFlush(new AccountUser("Owner", UUID.randomUUID() + "@example.invalid", "unused", false));
        outsider = users.saveAndFlush(new AccountUser("Other", UUID.randomUUID() + "@example.invalid", "unused", false));
        var actor = new AccountPrincipal(owner.getId(), owner.getAuthVersion());
        var portfolio = portfolios.create(actor, new PortfolioDtos.Create("Portfolio", null));
        portfolioId = portfolio.id();
        project = portfolios.createProject(actor, portfolio.id(), new PortfolioDtos.Create("Project", null)).id();
        flow = flows.saveAndFlush(new Flow(project, "Flow", "LOCAL")).getId();
    }

    @AfterEach void cleanup() {
        if (project != null) sql.update("DELETE FROM local_test_conversations WHERE project_id=?", project);
        if (flow != null) sql.update("DELETE FROM flows WHERE id=?", flow);
        if (project != null) sql.update("DELETE FROM projects WHERE id=?", project);
        if (portfolioId != null) {
            sql.update("DELETE FROM portfolio_members WHERE portfolio_id=?", portfolioId);
            sql.update("DELETE FROM portfolios WHERE id=?", portfolioId);
        }
        if (owner != null) users.deleteById(owner.getId());
        if (outsider != null) users.deleteById(outsider.getId());
    }

    @Test void savesListsAndClosesWithoutIbmAndProtectsAccess() throws Exception {
        String id = UUID.randomUUID().toString();
        String body = "{\"id\":\"" + id + "\",\"flowId\":\"" + flow + "\",\"canvasDirty\":true}";
        String url = "/api/v1/projects/" + project + "/local-test-conversations";
        mvc.perform(post(url).with(as(owner)).with(csrf()).contentType("application/json").content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.source").value("BROWSER_SIMULATION"));
        mvc.perform(post(url).with(as(owner)).with(csrf()).contentType("application/json").content(body)).andExpect(status().isOk());
        mvc.perform(get(url).with(as(owner))).andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/v1/local-test-conversations/" + id).with(as(outsider))).andExpect(status().isNotFound());
        String message = "{\"id\":\"" + UUID.randomUUID() + "\",\"sequence\":1,\"role\":\"user\",\"text\":\"Olá\"}";
        mvc.perform(post("/api/v1/local-test-conversations/" + id + "/messages").with(as(owner)).with(csrf()).contentType("application/json").content(message)).andExpect(status().isNoContent());
        verify(messages).put(anyString(), eq(id), any());
        mvc.perform(post("/api/v1/local-test-conversations/" + id + "/close").with(as(owner)).with(csrf())).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("CLOSED"));
        mvc.perform(post("/api/v1/local-test-conversations/" + id + "/messages").with(as(owner)).with(csrf()).contentType("application/json").content(message)).andExpect(status().isConflict());
        sql.update("DELETE FROM local_test_conversations WHERE id=?", id);
    }

    private static RequestPostProcessor as(AccountUser user) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(new AccountPrincipal(user.getId(), user.getAuthVersion()), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }
}
