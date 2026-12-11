package com.tabula.tabula_backend.flow;

import com.tabula.tabula_backend.flow.dto.ProjectNluDtos.*;
import com.tabula.tabula_backend.flow.repository.ProjectNluStore;
import com.tabula.tabula_backend.identity.model.AccountPrincipal;
import com.tabula.tabula_backend.identity.model.AccountUser;
import com.tabula.tabula_backend.identity.repository.UserRepository;
import com.tabula.tabula_backend.portfolio.dto.PortfolioDtos;
import com.tabula.tabula_backend.portfolio.service.PortfolioService;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
class ProjectNluTests {
    @Autowired WebApplicationContext context;
    @Autowired UserRepository users;
    @Autowired PortfolioService portfolios;
    @Autowired org.springframework.jdbc.core.JdbcTemplate sql;
    @MockitoBean ProjectNluStore store;
    MockMvc mvc;
    AccountUser owner, outsider;
    String project, portfolioId;
    @BeforeEach void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        owner = users.saveAndFlush(new AccountUser("Owner", UUID.randomUUID() + "@example.invalid", "unused", false));
        outsider = users.saveAndFlush(new AccountUser("Other", UUID.randomUUID() + "@example.invalid", "unused", false));
        var actor = new AccountPrincipal(owner.getId(), owner.getAuthVersion());
        var portfolio = portfolios.create(actor, new PortfolioDtos.Create("Portfolio", null));
        portfolioId = portfolio.id();
        project = portfolios.createProject(actor, portfolio.id(), new PortfolioDtos.Create("Projeto", null)).id();
    }
    @AfterEach void cleanup() {
        if (project != null) sql.update("DELETE FROM projects WHERE id=?", project);
        if (portfolioId != null) {
            sql.update("DELETE FROM portfolio_members WHERE portfolio_id=?", portfolioId);
            sql.update("DELETE FROM portfolios WHERE id=?", portfolioId);
        }
        if (owner != null) users.deleteById(owner.getId());
        if (outsider != null) users.deleteById(outsider.getId());
    }
    @Test void savesLibraryWithRevisionAndProtectsProject() throws Exception {
        var stored = new AtomicReference<Stored>();
        when(store.find(anyString(), anyString())).thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(store.save(anyString(), anyString(), anyLong(), any())).thenAnswer(inv -> {
            long expected = inv.getArgument(2);
            if ((stored.get() == null ? 0 : stored.get().revision()) != expected) return false;
            stored.set(new Stored(expected + 1, inv.getArgument(3))); return true;
        });
        String url = "/api/v1/projects/" + project + "/nlu-library";
        String body = "{\"intents\":[{\"name\":\"pagamento\",\"examples\":[\"Quero pagar\"]}],\"entities\":[{\"name\":\"cidade\",\"values\":[{\"value\":\"SP\",\"synonyms\":[\"São Paulo\"]}]}]}";
        mvc.perform(get(url).with(as(owner))).andExpect(status().isOk()).andExpect(header().string("ETag", "\"nlu-0\""));
        mvc.perform(put(url).with(as(owner)).with(csrf()).header("If-Match", "\"nlu-0\"").contentType("application/json").content(body)).andExpect(status().isOk()).andExpect(header().string("ETag", "\"nlu-1\""));
        mvc.perform(get(url).with(as(owner))).andExpect(jsonPath("$.intents[0].examples[0]").value("Quero pagar"));
        mvc.perform(put(url).with(as(owner)).with(csrf()).header("If-Match", "\"nlu-0\"").contentType("application/json").content(body)).andExpect(status().isPreconditionFailed());
        mvc.perform(put(url).with(as(owner)).with(csrf()).contentType("application/json").content(body)).andExpect(status().isPreconditionRequired());
        mvc.perform(get(url).with(as(outsider))).andExpect(status().isNotFound());
        mvc.perform(put(url).with(as(owner)).header("If-Match", "\"nlu-1\"").contentType("application/json").content(body)).andExpect(status().isForbidden());
    }
    @Test void rejectsDuplicatesAndInvalidNames() throws Exception {
        String url = "/api/v1/projects/" + project + "/nlu-library";
        String duplicate = "{\"intents\":[{\"name\":\"Oi\",\"examples\":[]},{\"name\":\"oi\",\"examples\":[]}],\"entities\":[]}";
        mvc.perform(put(url).with(as(owner)).with(csrf()).header("If-Match", "\"nlu-0\"").contentType("application/json").content(duplicate)).andExpect(status().isBadRequest());
        verify(store, never()).save(anyString(), anyString(), anyLong(), any());
    }
    private static RequestPostProcessor as(AccountUser user) {
        return authentication(UsernamePasswordAuthenticationToken.authenticated(new AccountPrincipal(user.getId(), user.getAuthVersion()), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }
}
