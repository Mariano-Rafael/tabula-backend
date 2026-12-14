package com.tabula.tabula_backend.identity;

import com.tabula.tabula_backend.identity.model.AccountUser;
import com.tabula.tabula_backend.identity.repository.AuthVerificationCodeRepository;
import com.tabula.tabula_backend.identity.repository.UserRepository;
import com.tabula.tabula_backend.identity.service.AuthEmailService;
import com.tabula.tabula_backend.identity.service.GoogleTokenVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@TestPropertySource(properties = {
        "tabula.auth.google-client-id=test-google-client.apps.googleusercontent.com",
        "tabula.auth.allow-self-registration=true"
})
class AuthFlowsTests {
    @Autowired
    WebApplicationContext webContext;
    @Autowired
    UserRepository users;
    @Autowired
    AuthVerificationCodeRepository verificationCodes;
    @Autowired
    PasswordEncoder passwords;
    @Autowired
    ObjectMapper mapper;

    @MockitoBean
    GoogleTokenVerifier googleVerifier;
    @MockitoBean
    AuthEmailService emailService;

    MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(webContext).apply(springSecurity()).build();
        verificationCodes.deleteAll();
        users.deleteAll();
        users.saveAndFlush(new AccountUser("Admin", "admin@tabula.dev", passwords.encode("AdminPass123!"), true));
    }

    @Test
    void exposesAuthConfigAndCompletesEmailOtpRegistrationAndPasswordReset() throws Exception {
        mvc.perform(get("/api/v1/auth/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.googleEnabled").value(true))
                .andExpect(jsonPath("$.allowSelfRegistration").value(true));

        CsrfSession session = fetchCsrf(new MockHttpSession());
        mvc.perform(post("/api/v1/auth/register/request")
                        .session(session.session)
                        .header(session.header, session.token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Maria\",\"email\":\"maria@tabula.dev\",\"password\":\"SenhaForte123!\"}"))
                .andExpect(status().isNoContent());

        ArgumentCaptor<String> regCode = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendRegistrationCode(eq("maria@tabula.dev"), eq("Maria"), regCode.capture(), anyInt());
        assertThat(regCode.getValue()).matches("\\d{6}");

        mvc.perform(post("/api/v1/auth/register/verify")
                        .session(session.session)
                        .header(session.header, session.token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"maria@tabula.dev\",\"code\":\"" + regCode.getValue() + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("maria@tabula.dev"))
                .andExpect(jsonPath("$.admin").value(false))
                .andExpect(jsonPath("$.authProvider").value("LOCAL"));

        CsrfSession resetSession = fetchCsrf(new MockHttpSession());
        mvc.perform(post("/api/v1/auth/password-reset/request")
                        .session(resetSession.session)
                        .header(resetSession.header, resetSession.token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"maria@tabula.dev\"}"))
                .andExpect(status().isNoContent());

        ArgumentCaptor<String> resetCode = ArgumentCaptor.forClass(String.class);
        verify(emailService).sendPasswordResetCode(eq("maria@tabula.dev"), eq("Maria"), resetCode.capture(), anyInt());

        mvc.perform(post("/api/v1/auth/password-reset/confirm")
                        .session(resetSession.session)
                        .header(resetSession.header, resetSession.token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"maria@tabula.dev\",\"code\":\"" + resetCode.getValue() + "\",\"newPassword\":\"NovaSenha456!\"}"))
                .andExpect(status().isNoContent());

        CsrfSession loginSession = fetchCsrf(new MockHttpSession());
        mvc.perform(post("/api/v1/auth/login")
                        .session(loginSession.session)
                        .header(loginSession.header, loginSession.token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"maria@tabula.dev\",\"password\":\"NovaSenha456!\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("maria@tabula.dev"));
    }

    @Test
    void signsInWithGoogleAndListsUsersAsAdmin() throws Exception {
        when(googleVerifier.verify("fake-google-jwt", "test-google-client.apps.googleusercontent.com"))
                .thenReturn(new GoogleTokenVerifier.GoogleClaims("google-sub-123", "amigo@gmail.com", true, "Amigo Teste"));

        CsrfSession googleSession = fetchCsrf(new MockHttpSession());
        mvc.perform(post("/api/v1/auth/google")
                        .session(googleSession.session)
                        .header(googleSession.header, googleSession.token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"credential\":\"fake-google-jwt\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("amigo@gmail.com"))
                .andExpect(jsonPath("$.authProvider").value("GOOGLE"))
                .andExpect(jsonPath("$.admin").value(false));

        // Login as admin and list users
        CsrfSession adminSession = fetchCsrf(new MockHttpSession());
        mvc.perform(post("/api/v1/auth/login")
                        .session(adminSession.session)
                        .header(adminSession.header, adminSession.token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"admin@tabula.dev\",\"password\":\"AdminPass123!\"}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/admin/users").session(adminSession.session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    private record CsrfSession(MockHttpSession session, String header, String token) {
    }

    private CsrfSession fetchCsrf(MockHttpSession session) throws Exception {
        MvcResult result = mvc.perform(get("/api/v1/auth/csrf").session(session))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = mapper.readTree(result.getResponse().getContentAsString());
        return new CsrfSession((MockHttpSession) result.getRequest().getSession(false),
                json.path("headerName").asString(), json.path("token").asString());
    }
}
