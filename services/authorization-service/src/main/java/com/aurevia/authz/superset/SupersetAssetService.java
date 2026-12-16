package com.aurevia.authz.superset;

import static com.aurevia.authz.superset.SupersetAssetModels.*;

import com.aurevia.authz.access.AccessAdministrationService;
import com.aurevia.authz.access.AccessModels.GrantCommand;
import com.aurevia.authz.access.AccessModels.GrantResult;
import com.aurevia.authz.identity.CanonicalIdentityResolver;
import com.aurevia.authz.observability.AuditTrail;
import com.aurevia.authz.openfga.RelationshipAuthorizationPort;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;


@Service
public class SupersetAssetService {
  /**
   * Wire vocabulary shared with the OpenAPI documentation (single source of truth).
   */
  public static final java.util.Set<String> ASSET_TYPES = java.util.Set.of("DASHBOARD", "CHART");
  public static final Map<String, String> LEVEL_ACTIONS = Map.of(
    "VIEW", "view", "EDIT", "update", "MANAGE", "admin");
  private final SupersetAssetRepository repository;
  private final RelationshipAuthorizationPort relationships;
  private final AccessAdministrationService access;
  private final AuditTrail auditTrail;
  private final SupersetInstanceService integrations;
  private final CanonicalIdentityResolver identities;

  public SupersetAssetService(SupersetAssetRepository repository,
                              RelationshipAuthorizationPort relationships, AccessAdministrationService access,
                              AuditTrail auditTrail, SupersetInstanceService integrations,
                              CanonicalIdentityResolver identities) {
    this.repository = repository;
    this.relationships = relationships;
    this.access = access;
    this.auditTrail = auditTrail;
    this.integrations = integrations;
    this.identities = identities;
  }

  public List<AssetView> assets() {
    return repository.assets();
  }

  public List<AssetGrantView> grants(UUID assetId) {
    return repository.grants(assetId);
  }

  public AccessOptions accessOptions() {
    return new AccessOptions(repository.grantSubjects(), List.of(
      new LevelOption("VIEW", "view", "مشاهده"),
      new LevelOption("EDIT", "update", "ویرایش"),
      new LevelOption("MANAGE", "admin", "مدیریت")));
  }

  public List<AssetView> assetsForSubject(String issuer, String subject, String instance) {
    String user = identities.openFgaUser(issuer, subject);
    List<AssetView> published = repository.publishedAssets(instance);
    if (relationships.check(user, "can_manage", "application:kandoo")) {
      return published;
    }
    return published.stream()
      .filter(asset -> canView(issuer, subject, asset)).toList();
  }

  public RuntimeAccess accessForSubject(String issuer, String subject, String instance,
                                        String path, String method, String query, String assetType, String assetId) {
    return accessForSubject(issuer, subject, instance, instance, path, method, query, assetType, assetId);
  }

  public RuntimeAccess accessForSubject(String issuer, String subject, String integration,
                                        String instance, String path, String method, String query, String assetType, String assetId) {
    String user = identities.openFgaUser(issuer, subject);
    if (!integrations.canAccess(issuer, subject, integration, instance)) {
      return new RuntimeAccess("DENY", "SUPERSET_INTEGRATION_DENIED", false);
    }
    if (relationships.check(user, "can_manage", "application:kandoo")) {
      return new RuntimeAccess("ALLOW", "SUPERSET_ADMIN_ALLOWED", true);
    }
    // The Superset designer role receives editor on the Superset catalog root.
    // OpenFGA inheritance makes that permission effective for every registered
    // dashboard and chart, while a viewer still needs an explicit asset grant.
    boolean designer = relationships.check(user, "can_edit", "external_resource:superset-public");
    List<AssetView> published = repository.publishedAssets(instance);
    List<AssetView> allowed = published.stream()
      .filter(asset -> canView(issuer, subject, asset)).toList();
    boolean hinted = assetId != null && !assetId.isBlank();
    List<AssetView> matchedAssets = published.stream()
      .filter(asset -> matches(asset, path, query, assetType, assetId)).toList();
    boolean matched = matchedAssets.stream().anyMatch(allowed::contains);
    boolean editAllowed = matchedAssets.stream()
      .anyMatch(asset -> relationships.check(user, "can_edit", assetObject(asset)));
    boolean read = Set.of("GET", "HEAD", "OPTIONS").contains(method.toUpperCase(Locale.ROOT));
    boolean common = read && isCommonRuntimePath(path);
    boolean favoriteStatus = read && canReadFavoriteStatus(allowed, path, query);
    boolean telemetry = "POST".equalsIgnoreCase(method) && path.startsWith("/superset/log");
    boolean dataQuery = "POST".equalsIgnoreCase(method) && path.startsWith("/api/v1/chart/data");
    // Superset persists a viewer's native-filter selection through this POST.
    // It does not alter the dashboard definition, and denying it stops the
    // dashboard SPA before it requests charts for a VIEW-only user.
    boolean dashboardFilterState = "POST".equalsIgnoreCase(method)
      && path.matches("/api/v1/dashboard/\\d{1,20}/filter_state(?:/[^/]+)?/?");
    // Explore stores transient form state before fetching a saved chart. This is
    // a cache operation, not a chart update, and still needs that chart's grant.
    boolean exploreForm = "POST".equalsIgnoreCase(method)
      && path.matches("/api/v1/explore/form_data/?")
      && "CHART".equalsIgnoreCase(assetType) && hinted && matched;
    boolean dashboardOrChartWrite = path.matches("/api/v1/(dashboard|chart)/.*")
      && Set.of("POST", "PUT", "PATCH", "DELETE").contains(method.toUpperCase(Locale.ROOT));
    boolean designerWrite = designer && matched && editAllowed && dashboardOrChartWrite;
    boolean granted = !allowed.isEmpty()
      && ((read && matched) || favoriteStatus || common || telemetry || exploreForm
      || (dataQuery && hinted && matched) || (dashboardFilterState && matched)
      || designerWrite || (designer && read));
    return new RuntimeAccess(granted ? "ALLOW" : "DENY",
      granted ? "SUPERSET_ASSET_ALLOWED" : "SUPERSET_ASSET_DENIED", editAllowed);
  }

  @Transactional
  public CreateResult create(AssetCommand raw, String actor) {
    String type = validateAssetType(raw.assetType());
    String externalId = validateExternalId(raw.externalId());
    String path = validateAssetPath(raw.urlPath());
    String instanceCode = blank(raw.instanceCode()) ? "operation-default" : raw.instanceCode();
    OperationInstance instance = repository.activeOperationInstance(instanceCode)
      .orElseThrow(() -> new IllegalArgumentException("Active operation Superset instance not found"));
    var existing = repository.existing(instance.id(), externalId, type);
    if (existing.isPresent()) {
      ExistingAsset item = existing.get();
      AssetCommand command = new AssetCommand(
        externalId,
        type,
        raw.title(),
        path,
        raw.ownerExternalId(),
        raw.published(),
        instanceCode
      );
      repository.update(item.id(), item.resourceId(), command);
      return new CreateResult(item.id(), item.resourceId(), item.resourceKey(), true);
    }
    UUID parentResourceId = repository.catalogParentId();
    UUID resourceId = UUID.randomUUID();
    UUID assetId = UUID.randomUUID();
    String key = "external_resource:superset/" + instanceCode + "/"
      + type.toLowerCase(Locale.ROOT) + "/" + externalId;
    AssetCommand command = new AssetCommand(externalId, type, raw.title(), path,
      raw.ownerExternalId(), false, instanceCode);
    repository.create(assetId, resourceId, parentResourceId, instance.id(), command, key);
    auditTrail.success("SUPERSET", "superset.resource.register", null, null, "superset_asset",
      assetId.toString(), raw.title(), "REGISTER", null,
      Map.of("externalId", externalId, "assetType", type, "published", false));
    return new CreateResult(assetId, resourceId, key, false);
  }

  @Transactional
  public GrantResult grant(UUID assetId, String subjectType, UUID subjectId, String level,
                           String actor) {
    String normalizedLevel = level == null ? "" : level.toUpperCase(Locale.ROOT);
    String actionKey = LEVEL_ACTIONS.get(normalizedLevel);
    if (actionKey == null) throw new IllegalArgumentException("level must be VIEW, EDIT, or MANAGE");
    GrantTarget target = repository.grantTarget(assetId, actionKey)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
        "Superset asset or access level not found"));
    return access.grant(new GrantCommand(null, subjectType, subjectId, target.resourceId(),
      target.actionId(), null), actor);
  }

  @Transactional
  public void revoke(UUID assetId, UUID grantId, String actor) {
    if (!repository.grantBelongsToAsset(assetId, grantId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Superset asset grant not found");
    }
    access.revoke(grantId, actor);
  }

  private boolean canView(String issuer, String subject, AssetView asset) {
    return relationships.check(identities.openFgaUser(issuer, subject), "can_view", assetObject(asset));
  }

  private static String assetObject(AssetView asset) {
    return "external_resource:"
      + asset.resourceKey().replaceFirst("^external_resource:", "").replace(':', '/');
  }

  private static boolean isCommonRuntimePath(String path) {
    return path.equals("/") || path.startsWith("/login") || path.startsWith("/logout")
      || path.startsWith("/health") || path.startsWith("/static/") || path.startsWith("/api/v1/me")
      || path.startsWith("/api/v1/security/csrf_token")
      || path.startsWith("/api/v1/menu/") || path.endsWith("/_info");
  }

  private static boolean canReadFavoriteStatus(List<AssetView> allowed, String path, String query) {
    if (!path.matches("/api/v1/(dashboard|chart)/favorite_status/?") || blank(query)) return false;
    String type = path.contains("/dashboard/") ? "DASHBOARD" : "CHART";
    List<String> parameters = java.util.Arrays.stream(query.split("&"))
      .filter(parameter -> parameter.startsWith("q=")).toList();
    if (parameters.size() != 1) return false;
    try {
      String rison = java.net.URLDecoder.decode(parameters.getFirst().substring(2), java.nio.charset.StandardCharsets.UTF_8);
      var ids = java.util.regex.Pattern.compile("^!\\((\\d{1,20}(?:,\\d{1,20})*)\\)$").matcher(rison);
      if (!ids.matches()) return false;
      return java.util.Arrays.stream(ids.group(1).split(",")).allMatch(id -> allowed.stream()
        .anyMatch(asset -> type.equals(asset.assetType()) && id.equals(asset.externalId())));
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }

  private static boolean matches(
    AssetView asset,
    String path,
    String query,
    String hintedType,
    String hintedId) {

    if (normalize(path).equals(normalize(asset.urlPath()))) {
      return true;
    }

    String id = asset.externalId();

    if (!blank(hintedId)
      && id.equals(hintedId)
      && (blank(hintedType)
      || asset.assetType().equalsIgnoreCase(hintedType))) {
      return true;
    }

    boolean dashboard =
      "DASHBOARD".equalsIgnoreCase(asset.assetType());

    String kind = dashboard ? "dashboard" : "chart";
    String queryKey = dashboard ? "dashboard_id" : "slice_id";

    // Superset may address a dashboard dependency by its slug instead of
    // its numeric external ID.
    //
    // Example:
    //   externalId = "7"
    //   urlPath    = "/superset/dashboard/world_health/"
    //   request    = "/api/v1/dashboard/world_health/datasets"
    String dashboardSlug = dashboard
      ? dashboardSlug(asset.urlPath())
      : null;

    boolean dashboardDependencies =
      dashboard
        && (
        path.matches(
          "/api/v1/dashboard/"
            + java.util.regex.Pattern.quote(id)
            + "/(?:charts|datasets)/?")
          ||
          (!blank(dashboardSlug)
            && path.matches(
            "/api/v1/dashboard/"
              + java.util.regex.Pattern.quote(dashboardSlug)
              + "/(?:charts|datasets)/?"))
      );

    boolean dashboardFilterState =
      dashboard
        && (
        path.matches(
          "/api/v1/dashboard/"
            + java.util.regex.Pattern.quote(id)
            + "/filter_state(?:/[^/]+)?/?")
          ||
          (!blank(dashboardSlug)
            && path.matches(
            "/api/v1/dashboard/"
              + java.util.regex.Pattern.quote(dashboardSlug)
              + "/filter_state(?:/[^/]+)?/?"))
      );

    boolean directAssetPath =
      path.matches(
        ".*/"
          + kind
          + "/"
          + java.util.regex.Pattern.quote(id)
          + "/?$")
        ||
        (dashboard
          && !blank(dashboardSlug)
          && path.matches(
          ".*/dashboard/"
            + java.util.regex.Pattern.quote(dashboardSlug)
            + "/?$"));

    boolean queryMatch =
      query.matches(
        "(?:^|.*&)"
          + queryKey
          + "="
          + java.util.regex.Pattern.quote(id)
          + "(?:&.*)?");

    return dashboardDependencies
      || dashboardFilterState
      || directAssetPath
      || queryMatch;
  }

  private static String dashboardSlug(String urlPath) {
    if (blank(urlPath)) {
      return null;
    }

    var matcher = java.util.regex.Pattern
      .compile("^/superset/dashboard/([^/?#]+)/?$")
      .matcher(urlPath);

    return matcher.matches() ? matcher.group(1) : null;
  }

  private static String validateAssetType(String value) {
    String type = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    if (!ASSET_TYPES.contains(type)) {
      throw new IllegalArgumentException("Invalid Superset asset type");
    }
    return type;
  }

  private static String validateExternalId(String value) {
    String id = value == null ? "" : value.trim();
    if (!id.matches("[A-Za-z0-9._-]{1,255}")) {
      throw new IllegalArgumentException("Invalid Superset asset id");
    }
    return id;
  }

  private static String validateAssetPath(String value) {
    String path = normalize(value);
    if (!path.startsWith("/") || path.contains("..") || path.contains("\\")
      || path.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("Invalid Superset asset path");
    }
    return path;
  }

  private static String normalize(String path) {
    if (blank(path)) return "/";
    return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  public void setPublished(UUID assetId, boolean published) {
    repository.setPublished(assetId, published);
  }
}

