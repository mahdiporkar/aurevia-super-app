package com.aurevia.bff.outboundauth;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import org.springframework.stereotype.Component;

@Component
class LegacyTokenResponseParser {

  private final ObjectMapper json;

  LegacyTokenResponseParser(ObjectMapper json) {
    this.json = json;
  }

  Parsed parse(byte[] body, OutboundAuthProfile p) {
    if (body.length == 0 || body.length > p.maxSize()) {
      throw new IllegalStateException("Invalid token response");
    }

    try {
      JsonNode root = json.readTree(body);

      String access = text(root, p.tokenPointer());
      if (access == null || access.isBlank() || access.length() > 16384) {
        throw new IllegalStateException("Invalid token response");
      }

      Instant expiresAt = resolveExpiry(
        root,
        access,
        p.expiresPointer()
      );

      String tokenType = value(
        text(root, p.typePointer()),
        p.scheme()
      );

      return new Parsed(
        access,
        tokenType,
        expiresAt
      );

    } catch (IllegalStateException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("Malformed token response");
    }
  }

  private Instant resolveExpiry(
    JsonNode root,
    String accessToken,
    String expiresPointer
  ) {
    /*
     * If the token endpoint explicitly provides expires_in,
     * use it and keep the bounded lifetime validation.
     */
    if (expiresPointer != null && !expiresPointer.isBlank()) {
      long expires = number(root, expiresPointer);

      if (expires <= 0 || expires > 86400) {
        throw new IllegalStateException("Invalid token lifetime");
      }

      return Instant.now().plusSeconds(expires);
    }

    /*
     * If expires_in is not provided, derive the cache expiry
     * from the JWT exp claim.
     */
    return jwtExpiry(accessToken);
  }

  private Instant jwtExpiry(String accessToken) {
    try {
      String[] parts = accessToken.split("\\.");

      if (parts.length != 3) {
        throw new IllegalStateException(
          "Legacy token lifetime is unavailable"
        );
      }

      byte[] decoded = Base64
        .getUrlDecoder()
        .decode(parts[1]);

      JsonNode payload = json.readTree(
        new String(decoded, StandardCharsets.UTF_8)
      );

      JsonNode exp = payload.get("exp");

      if (exp == null || !exp.canConvertToLong()) {
        throw new IllegalStateException(
          "Legacy JWT does not contain a valid exp claim"
        );
      }

      long expSeconds = exp.longValue();

      if (expSeconds <= 0) {
        throw new IllegalStateException(
          "Legacy JWT does not contain a valid exp claim"
        );
      }

      Instant expiresAt = Instant.ofEpochSecond(expSeconds);
      Instant now = Instant.now();

      if (!expiresAt.isAfter(now)) {
        throw new IllegalStateException(
          "Legacy JWT is already expired"
        );
      }

      return expiresAt;

    } catch (IllegalStateException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException(
        "Legacy token lifetime is unavailable",
        e
      );
    }
  private static JsonNode node(
    JsonNode root,
    String pointer
  ) {
    return pointer == null || pointer.isBlank()
      ? null
      : root.at(pointer);
  }

  private static String text(
    JsonNode root,
    String pointer
  ) {
    JsonNode node = node(root, pointer);

    return node == null ||
      node.isMissingNode() ||
      node.isNull()
      ? null
      : node.asText();
  }

  private static long number(
    JsonNode root,
    String pointer
  ) {
    JsonNode node = node(root, pointer);

    return node != null && node.canConvertToLong()
      ? node.longValue()
      : -1;
  }

  private static String value(
    String first,
    String fallback
  ) {
    return first == null || first.isBlank()
      ? fallback
      : first;
  }

  record Parsed(
    String accessToken,
    String tokenType,
    Instant expiresAt
  ) {
    @Override
    public String toString() {
      return "Parsed[REDACTED]";
    }
  }
}
