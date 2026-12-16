package com.aurevia.bff.security;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;

@RestController
public class OidcLogoutController {

  private static final String REGISTRATION_ID = "public-iam";

  private final ReactiveClientRegistrationRepository registrations;

  public OidcLogoutController(
    ReactiveClientRegistrationRepository registrations) {
    this.registrations = registrations;
  }

  @GetMapping("/api/v1/auth/logout-url")
  public Mono<Map<String, String>> logoutUrl(ServerHttpRequest request) {

    return registrations
      .findByRegistrationId(REGISTRATION_ID)
      .switchIfEmpty(Mono.error(
        new IllegalStateException(
          "OIDC registration not found: " + REGISTRATION_ID)))
      .map(registration -> {

        Object endpoint =
          registration
            .getProviderDetails()
            .getConfigurationMetadata()
            .get("end_session_endpoint");

        if (endpoint == null ||
          String.valueOf(endpoint).isBlank()) {

          throw new IllegalStateException(
            "OIDC end_session_endpoint is not configured");
        }

        String clientId = registration.getClientId();

        /*
         * Build the public Kandoo base URL from the incoming request.
         *
         * Local:
         *   http://localhost:8443
         *
         * Server:
         *   uses the host/scheme seen by the BFF/proxy.
         */
        String scheme = request.getURI().getScheme();
        String authority = request.getURI().getRawAuthority();

        String baseUrl = scheme + "://" + authority;

        /*
         * After Keycloak logout, return to Kandoo's login endpoint.
         * Kandoo will then start a fresh OIDC login flow.
         */
        String postLogoutRedirectUri =
          baseUrl + "/auth/login";

        String logoutUrl =
          String.valueOf(endpoint)
            + "?client_id="
            + encode(clientId)
            + "&post_logout_redirect_uri="
            + encode(postLogoutRedirectUri);

        return Map.of("url", logoutUrl);
      });
  }

  private static String encode(String value) {
    return URLEncoder.encode(
      value,
      StandardCharsets.UTF_8);
  }
}
