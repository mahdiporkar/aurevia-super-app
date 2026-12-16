package com.aurevia.bff.api;

import java.security.Principal;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import com.aurevia.bff.outboundauth.LegacyTokenManager;
import com.aurevia.bff.security.SessionIdentity;
import com.aurevia.bff.security.DynamicClientRegistrationRepository;
import com.aurevia.bff.proxy.GatewayTargetPolicy;
import com.aurevia.bff.proxy.GatewayWebClientFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@RestController
public class AdminProxyController {
  private static final Logger log =
    LoggerFactory.getLogger(AdminProxyController.class);
  private final WebClient authorizationClient;
  private final GatewayWebClientFactory gateways;
  private final GatewayTargetPolicy gatewayTargets;
  private final LegacyTokenManager legacyTokens;
  private final DynamicClientRegistrationRepository identityProviders;

  public AdminProxyController(
    @Qualifier("authorizationWebClient") WebClient authorizationClient,
    GatewayWebClientFactory gateways,
    GatewayTargetPolicy gatewayTargets,LegacyTokenManager legacyTokens,
    DynamicClientRegistrationRepository identityProviders) {
    this.authorizationClient = authorizationClient;
    this.gateways = gateways;
    this.gatewayTargets = gatewayTargets;
    this.legacyTokens=legacyTokens;
    this.identityProviders=identityProviders;
  }
  @PostMapping("/api/v1/admin/outbound-auth-profiles/{id}/token-test")
  public Mono<ResponseEntity<Map<String,Object>>> tokenTest(
    @PathVariable String id,
    Principal principal
  ) {
    long start = System.nanoTime();

    return requireProfilePermission(principal, "test")
      .then(legacyTokens.test(id))
      .thenReturn(ResponseEntity.ok(
        result(true, (System.nanoTime() - start) / 1_000_000, "TOKEN_ACQUIRED")
      ))
      .onErrorResume(ResponseStatusException.class, error ->
        Mono.just(ResponseEntity.status(error.getStatusCode()).body(
          result(false, (System.nanoTime() - start) / 1_000_000, "ACCESS_DENIED")
        ))
      )
      .onErrorResume(error -> {
        log.error("TOKEN TEST FAILED profileId={}", id, error);

        return Mono.just(ResponseEntity.status(502).body(
          result(
            false,
            (System.nanoTime() - start) / 1_000_000,
            "TOKEN_ACQUISITION_FAILED"
          )
        ));
      });
  }
  @PostMapping("/api/v1/admin/outbound-auth-profiles/{id}/connection-test")
  public Mono<ResponseEntity<Map<String,Object>>> connectionTest(@PathVariable String id,Principal principal){long start=System.nanoTime();return requireProfilePermission(principal,"test").then(legacyTokens.validateConnection(id)).thenReturn(ResponseEntity.ok(result(true,(System.nanoTime()-start)/1_000_000,"CONNECTION_APPROVED"))).onErrorResume(ResponseStatusException.class,error->Mono.just(ResponseEntity.status(error.getStatusCode()).body(result(false,(System.nanoTime()-start)/1_000_000,"ACCESS_DENIED")))).onErrorReturn(ResponseEntity.status(502).body(result(false,(System.nanoTime()-start)/1_000_000,"CONNECTION_REJECTED")));}
  @PostMapping("/api/v1/admin/outbound-auth-profiles/{id}/invalidate-token")
  public Mono<ResponseEntity<Map<String,Object>>> invalidate(@PathVariable String id,Principal principal){return requireProfilePermission(principal,"invalidate-token").then(legacyTokens.invalidate(id)).thenReturn(ResponseEntity.ok(Map.of("success",true,"code","CACHE_INVALIDATED")));}
  @GetMapping("/api/v1/admin/outbound-auth-profiles/{id}/cache-status")
  public Mono<ResponseEntity<Map<String,Object>>> cacheStatus(@PathVariable String id,Principal principal){return requireProfilePermission(principal,"view").then(legacyTokens.cacheStatus(id)).map(cached->ResponseEntity.ok(Map.of("cached",cached)));}
  private Mono<Void> requireProfilePermission(Principal principal,String action){
    SessionIdentity identity=SessionIdentity.from(principal);
    Map<String,Object> check=Map.of("subjectId",identity.subject(),"issuer",identity.issuer(),
      "resource","resource:integration.auth-profile","action",action,"context",Map.of(),
      "correlationId",UUID.randomUUID().toString());
    return authorizationClient.post().uri("/internal/v1/authorize/check")
      .contentType(MediaType.APPLICATION_JSON).bodyValue(check).retrieve().bodyToMono(Map.class)
      .filter(decision->"ALLOW".equals(decision.get("result")))
      .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN))).then();
  }
  private static Map<String,Object> result(boolean success,long latency,String code){return Map.of("success",success,"latencyMs",latency,"code",code);}

  /** Connectivity is tested server-side against the fixed approved Gateway client. */
  @PostMapping("/api/v1/admin/service-targets/{id}/health-check")
  public Mono<ResponseEntity<Map<String,Object>>> health(@PathVariable UUID id,Principal principal) {
    SessionIdentity identity=SessionIdentity.from(principal);
    long started=System.nanoTime();
    return authorizationClient.get().uri("/internal/v1/registry/service-targets/{id}",id)
      .headers(headers -> actorHeaders(headers,identity)).retrieve().bodyToMono(Map.class)
      .flatMap(target -> gateways.client(((Number)target.get("connect_timeout_ms")).intValue())
        .get().uri(gatewayTargets.resolve(
          String.valueOf(target.get("gateway_base_url")),
          String.valueOf(target.get("health_check_path")),null))
        .exchangeToMono(response -> Mono.just(ResponseEntity.ok(Map.of(
          "healthy",response.statusCode().is2xxSuccessful(),"status",response.statusCode().value(),
          "latencyMs",(System.nanoTime()-started)/1_000_000,"checkedTarget",target.get("code")))))
        .timeout(Duration.ofMillis(((Number)target.get("response_timeout_ms")).longValue())));
  }

  @RequestMapping("/api/v1/admin/{*path}")
  public Mono<ResponseEntity<byte[]>> proxy(
    @PathVariable("path") String path,
    @RequestBody(required = false) Mono<byte[]> requestBody,
    ServerWebExchange exchange,
    Principal principal) {
    SessionIdentity identity=SessionIdentity.from(principal);
    String query = exchange.getRequest().getURI().getRawQuery();
    String targetUri = "/internal/v1/registry" + path
      + (query == null ? "" : "?" + query);

    return authorizationClient
      .method(exchange.getRequest().getMethod())
      .uri(targetUri)
      .contentType(MediaType.APPLICATION_JSON)
      .headers(headers -> actorHeaders(headers,identity))
      .body(requestBody, byte[].class)
      .exchangeToMono(response -> response.bodyToMono(byte[].class)
        .defaultIfEmpty(new byte[0])
        .map(bytes -> ResponseEntity
          .status(response.statusCode())
          .contentType(MediaType.APPLICATION_JSON)
          .body(bytes)))
      .flatMap(entity -> {
        if(entity.getStatusCode().is2xxSuccessful()&&mutatesIdentityProvider(path,exchange))
          identityProviders.invalidateAll();
        return entity.getStatusCode().is2xxSuccessful() && mutatesProfile(path,exchange)
          ? legacyTokens.invalidate(profileId(path)).thenReturn(entity) : Mono.just(entity);
      });
  }
  private static boolean mutatesProfile(String path,ServerWebExchange exchange){return path.matches("/outbound-auth-profiles/[0-9a-fA-F-]+(?:/status)?")&&Set.of("PUT","PATCH").contains(exchange.getRequest().getMethod().name());}
  private static String profileId(String path){return path.split("/")[2];}
  private static boolean mutatesIdentityProvider(String path,ServerWebExchange exchange){return
    path.startsWith("/identity-providers")&&!Set.of("GET","HEAD").contains(
      exchange.getRequest().getMethod().name());}
  private static void actorHeaders(org.springframework.http.HttpHeaders headers,
                                   SessionIdentity identity) {
    headers.set("X-Actor", identity.username());
    headers.set("X-Actor-Subject", identity.subject());
    headers.set("X-Actor-Issuer", identity.issuer());
  }
}
