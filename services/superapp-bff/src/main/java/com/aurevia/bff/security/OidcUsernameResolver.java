package com.aurevia.bff.security;

import java.util.Map;
import org.springframework.security.oauth2.client.registration.ClientRegistration;

final class OidcUsernameResolver {
  private OidcUsernameResolver() {}

  static String resolve(Map<String, Object> claims, ClientRegistration registration) {
    Object configured = registration.getProviderDetails()
        .getConfigurationMetadata()
        .get(DynamicClientRegistrationRepository.USERNAME_CLAIM);

    String claimName = configured == null || String.valueOf(configured).isBlank()
        ? "preferred_username"
        : String.valueOf(configured);

    Object value = claims.get(claimName);
    if (value == null) return null;

    String username = String.valueOf(value).trim();
    return username.isBlank() ? null : username;
  }
}
