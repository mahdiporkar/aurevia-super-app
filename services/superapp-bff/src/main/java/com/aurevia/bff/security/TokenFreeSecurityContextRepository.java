package com.aurevia.bff.security;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.web.server.context.ServerSecurityContextRepository;
import org.springframework.security.web.server.context.WebSessionServerSecurityContextRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
public final class TokenFreeSecurityContextRepository implements ServerSecurityContextRepository {
  private final WebSessionServerSecurityContextRepository delegate =
      new WebSessionServerSecurityContextRepository();

  private final ReactiveClientRegistrationRepository registrations;

  public TokenFreeSecurityContextRepository(
      ReactiveClientRegistrationRepository registrations) {
    this.registrations = registrations;
  }

  @Override
  public Mono<Void> save(ServerWebExchange exchange, SecurityContext context) {
    if (context == null || context.getAuthentication() == null) {
      return delegate.save(exchange, context);
    }

    Authentication authentication = context.getAuthentication();

    if (authentication.getPrincipal() instanceof SessionIdentity) {
      return delegate.save(exchange, context);
    }

    if (authentication instanceof OAuth2AuthenticationToken oauth) {
      return registrations.findByRegistrationId(oauth.getAuthorizedClientRegistrationId())
          .switchIfEmpty(Mono.error(
              new IllegalStateException("OIDC client registration not found")))
          .flatMap(registration -> {
            String username = OidcUsernameResolver.resolve(
                oauth.getPrincipal().getAttributes(), registration);

            if (username == null) {
              return Mono.error(
                  new IllegalStateException("OIDC username claim is missing"));
            }

            SessionIdentity original = SessionIdentity.from(oauth);
            SessionIdentity identity = new SessionIdentity(
                original.issuer(), original.subject(), username);

            return saveTokenFree(exchange, authentication, identity);
          });
    }

    return saveTokenFree(
        exchange, authentication, SessionIdentity.from(authentication));
  }

  private Mono<Void> saveTokenFree(
      ServerWebExchange exchange,
      Authentication authentication,
      SessionIdentity identity) {

    Authentication tokenFree = UsernamePasswordAuthenticationToken.authenticated(
        identity, null, authentication.getAuthorities().stream()
            .map(GrantedAuthority::getAuthority)
            .filter(value -> value != null && !value.isBlank())
            .distinct()
            .map(SimpleGrantedAuthority::new)
            .toList());

    return delegate.save(exchange, new SecurityContextImpl(tokenFree));
  }

  @Override
  public Mono<SecurityContext> load(ServerWebExchange exchange) {
    return delegate.load(exchange);
  }
}
