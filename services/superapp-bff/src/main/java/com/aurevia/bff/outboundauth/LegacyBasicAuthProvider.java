
package com.aurevia.bff.outboundauth;

import com.aurevia.bff.api.AuthorizationServiceClient;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

@Component
public final class LegacyBasicAuthProvider
  implements OutboundTokenProvider {

  private final AuthorizationServiceClient authorization;
  private final SecretResolver secrets;

  LegacyBasicAuthProvider(
    AuthorizationServiceClient authorization,
    SecretResolver secrets) {

    this.authorization = authorization;
    this.secrets = secrets;
  }

  @Override
  public boolean supports(OutboundAuthMode mode) {
    return mode == OutboundAuthMode.LEGACY_BASIC_AUTH;
  }

  @Override
  public Mono<OutboundCredential> resolve(
    ServiceTarget target,
    AuthenticatedSession session,
    RequestContext context) {

    return Mono.defer(() ->
        authorization.outboundAuthProfile(target.authProfileId())
          .map(OutboundAuthProfile::from)
          .flatMap(profile -> {

            if (!supports(target.authMode())
              || profile.mode() != OutboundAuthMode.LEGACY_BASIC_AUTH
              || !profile.id().equals(target.authProfileId())
              || profile.version() != target.authProfileVersion()
              || !"Basic".equals(profile.scheme())
              || !"HTTP_BASIC".equals(profile.requestFormat())
              || !"INTERNAL_LEGACY_HEADER".equals(profile.transport())) {

              return Mono.error(new IllegalStateException(
                "Invalid Basic Auth profile"));
            }

            return secrets.resolve(
              new SecretResolver.SecretReference(
                profile.credentialSecretRef()));
          })
          .map(this::createCredential)
          .switchIfEmpty(Mono.error(new IllegalStateException(
            "Basic Auth credential unavailable")))
      )
      .onErrorMap(error -> new ResponseStatusException(
        HttpStatus.BAD_GATEWAY,
        "Legacy Basic authentication unavailable"));
  }

  private OutboundCredential createCredential(
    SecretResolver.ResolvedSecret secret) {

    String username = secret.username();
    String password = secret.password();

    if (username == null
      || username.isBlank()
      || username.contains(":")
      || password == null
      || password.isEmpty()
      || username.chars().anyMatch(Character::isISOControl)
      || password.chars().anyMatch(Character::isISOControl)) {

      throw new IllegalStateException(
        "Invalid Basic Auth credentials");
    }

    String encoded = Base64.getEncoder().encodeToString(
      (username + ":" + password)
        .getBytes(StandardCharsets.UTF_8));

    return new OutboundCredential(
      "Basic",
      encoded,
      true);
  }

  @Override
  public Mono<Void> invalidate(
    ServiceTarget target,
    InvalidationReason reason) {

    return Mono.empty();
  }
}
