package com.tabula.tabula_backend.integration;

import com.tabula.tabula_backend.integration.client.IbmNlpClient;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "ibm.watson.api-key=test-secret",
        "ibm.watson.service-url=https://api.us-south.assistant.watson.cloud.ibm.com/instances/test",
        "IBM_NLP_URL=https://us-south.ml.cloud.ibm.com/ml/v4/deployments/test/predictions",
        "IBM_NLP_API_KEY=test-nlp-key"})
class SentimentControllerTests {
    @Autowired
    WebApplicationContext context;
    @MockitoBean
    IbmNlpClient client;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void scoreReturnsNormalizedSentiment() throws Exception {
        when(client.score("O atendimento demorou demais.")).thenReturn(Map.of("predictions",
                List.of(Map.of("values", List.of(List.of("NEGATIVO", -0.8944))))));
        mvc.perform(post("/api/v1/score").with(user("u@example.com").roles("USER")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"O atendimento demorou demais.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sentiment").value("NEGATIVO"))
                .andExpect(jsonPath("$.confidence").value(-0.8944));
    }

    @Test
    void scoreRequiresAuthentication() throws Exception {
        mvc.perform(post("/api/v1/score").with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Olá\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void scoreRequiresCsrf() throws Exception {
        mvc.perform(post("/api/v1/score").with(user("u@example.com").roles("USER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"Olá\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void blankTextIsRejected() throws Exception {
        mvc.perform(post("/api/v1/score").with(user("u@example.com").roles("USER")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }
}
