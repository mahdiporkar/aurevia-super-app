package com.aurevia.authz.directory;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Hashtable;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import javax.naming.Context;
import javax.naming.NamingEnumeration;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.Control;
import javax.naming.ldap.InitialLdapContext;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.PagedResultsControl;
import javax.naming.ldap.PagedResultsResponseControl;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Paged, fail-closed service-account synchronization. User passwords never enter this service. */
@Component
public final class ActiveDirectorySyncJob {
  private final ActiveDirectorySyncRepository directory;
  private final OuAccessService access;
  private final TransactionTemplate transactions;
  private final boolean enabled;
  private final String url;
  private final String baseDn;
  private final String bindDn;
  private final String bindPassword;
  private final String issuer;
  private final int pageSize;
  private final double maxRemovalRatio;

  public ActiveDirectorySyncJob(ActiveDirectorySyncRepository directory,OuAccessService access,
      TransactionTemplate transactions,
      @Value("${kandoo.directory.enabled:false}") boolean enabled,
      @Value("${kandoo.directory.url:}") String url,
      @Value("${kandoo.directory.base-dn:}") String baseDn,
      @Value("${kandoo.directory.bind-dn:}") String bindDn,
      @Value("${kandoo.directory.bind-password:}") String bindPassword,
      @Value("${kandoo.directory.issuer:}") String issuer,
      @Value("${kandoo.directory.page-size:500}") int pageSize,
      @Value("${kandoo.directory.max-removal-ratio:0.25}") double maxRemovalRatio,
      @Value("${kandoo.directory.require-tls:false}") boolean requireTls) {
    this.directory=directory;this.access=access;this.transactions=transactions;
    this.enabled=enabled;this.url=url;this.baseDn=baseDn;this.bindDn=bindDn;
    this.bindPassword=bindPassword;this.issuer=issuer;this.pageSize=pageSize;
    this.maxRemovalRatio=maxRemovalRatio;
    if(enabled) validateConfiguration(requireTls);
  }

  @Scheduled(fixedDelayString="${kandoo.directory.sync-interval-ms:300000}")
  public void synchronize() {
    if(!enabled) return;
    UUID run=UUID.randomUUID();
    directory.startRun(run);
    int discoveredOus=0;
    int discoveredUsers=0;
    InitialLdapContext ldap=null;
    try {
      ldap=context();
      List<OuObservation> ous=readOus(ldap);
      List<UserObservation> users=readUsers(ldap);
      discoveredOus=ous.size();discoveredUsers=users.size();
      requireCompleteSnapshot("organizational units",discoveredOus);
      requireCompleteSnapshot("users",discoveredUsers);
      applySnapshot(run, ous, users);
    } catch(Exception failure) {
      String safe=failure.getClass().getSimpleName()+": directory synchronization failed";
      directory.failRun(run,discoveredOus,discoveredUsers,safe);
    } finally {
      if(ldap!=null) try { ldap.close(); } catch(Exception ignored) { /* best effort */ }
    }
  }

  private List<OuObservation> readOus(InitialLdapContext ldap) throws Exception {
    List<OuObservation> result=new ArrayList<>();
    pagedSearch(ldap,"(objectClass=organizationalUnit)",
        new String[]{"distinguishedName","objectGUID","ou","name"},entry->{
          try {
            Attributes attributes=entry.getAttributes();
            String dn=value(attributes,"distinguishedName",entry.getNameInNamespace());
            result.add(new OuObservation(guid(attributes.get("objectGUID")),dn,
                DirectoryDnParser.parseUser("CN=_sync_,"+dn)));
          } catch(Exception error) { throw new DirectoryReadException(error); }
        });
    return result;
  }

  private UUID resolveSnapshotOu(
    String userDn,
    Map<String, UUID> ouIds) {

    try {
      LdapName name = new LdapName(
        DirectoryDnParser.canonicalDn(userDn)
      );

      for (int i = name.size() - 2; i >= 0; i--) {

        if ("OU".equalsIgnoreCase(
          name.getRdn(i).getType())) {

          String ouDn = name.getPrefix(i + 1)
            .toString()
            .toLowerCase(Locale.ROOT);

          UUID ouId = ouIds.get(ouDn);

          if (ouId == null) {
            throw new IllegalStateException(
              "User OU missing from directory snapshot"
            );
          }

          return ouId;
        }
      }

      return null;

    } catch (javax.naming.InvalidNameException error) {
      throw new DirectoryReadException(error);
    }
  }


  private List<UserObservation> readUsers(InitialLdapContext ldap) throws Exception {
    List<UserObservation> result=new ArrayList<>();
    pagedSearch(ldap,"(&(objectCategory=person)(objectClass=user))",
        new String[]{"distinguishedName","objectGUID","sAMAccountName"},entry->{
          try {
            Attributes attributes=entry.getAttributes();
            result.add(new UserObservation(guid(attributes.get("objectGUID")),
                value(attributes,"distinguishedName",entry.getNameInNamespace())));
          } catch(Exception error) { throw new DirectoryReadException(error); }
        });
    return result;
  }



  private void applySnapshot(
    UUID run,
    List<OuObservation> ous,
    List<UserObservation> users) {

    Set<String> observedOus = new HashSet<>(
      ous.stream().map(OuObservation::externalId).toList()
    );

    Set<String> observedUsers = new HashSet<>(
      users.stream().map(UserObservation::externalId).toList()
    );

    transactions.executeWithoutResult(status -> {

      directory.lockAccessGroupMutation();

      // Shared lock with Login Sync.
      directory.lockOuSync(issuer);

      // Validate user removals before applying changes.
      rejectLargeRemoval(
        directory.userRemovalStats(issuer, observedUsers)
      );

      Map<String, UUID> ouIds = new HashMap<>();

      // Insert or update OUs.
      for (OuObservation ou : ous) {
        ouIds.put(
          DirectoryDnParser.canonicalDn(ou.dn())
            .toLowerCase(Locale.ROOT),
          upsertOu(ou)
        );
      }

      // Rebuild OU hierarchy.
      for (var entry : ouIds.entrySet()) {
        try {
          String parent = parentOuDn(entry.getKey());

          directory.updateOuParent(
            entry.getValue(),
            parent == null
              ? null
              : ouIds.get(parent.toLowerCase(Locale.ROOT))
          );

        } catch (Exception error) {
          throw new DirectoryReadException(error);
        }
      }

      // Validate and deactivate missing OUs.
      rejectLargeRemoval(
        directory.ouRemovalStats(issuer, observedOus)
      );

      directory.deactivateMissingOus(issuer, observedOus);

      // Synchronize existing Kandoo users.
      for (UserObservation user : users) {

        List<UUID> linked =
          directory.linkedUsers(issuer, user.externalId());

        if (linked.isEmpty()) {
          continue;
        }

        UUID ouId = resolveSnapshotOu(user.dn(), ouIds);

        for (UUID userId : linked) {
          access.syncSnapshotAssignment(
            userId,
            issuer,
            ouId
          );
        }
      }


      // Deactivate missing or invalid assignments.
      List<UUID> removedUsers =
        directory.deactivateMissingUserAssignments(
          issuer,
          observedUsers
        );

      // Recalculate affected memberships.
      removedUsers.forEach(access::recalculateUser);
      directory.usersForOuRecalculation()
        .forEach(access::recalculateUser);
      directory.completeRun(
        run,
        ous.size(),
        users.size()
      );
    });
  }



  private void rejectLargeRemoval(ActiveDirectorySyncRepository.RemovalStats removal) {
    if(removal.active()>0 && ((double)removal.missing()/removal.active())>maxRemovalRatio) {
      throw new IllegalStateException("Directory removal safety threshold exceeded");
    }
  }


  private void pagedSearch(
    InitialLdapContext ldap,
    String filter,
    String[] attributes,
    Consumer<SearchResult> consumer) throws Exception {

    byte[] cookie = null;

    do {
      ldap.setRequestControls(new Control[]{
        new PagedResultsControl(
          pageSize, cookie, Control.CRITICAL)
      });

      SearchControls controls = new SearchControls();
      controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
      controls.setReturningAttributes(attributes);

      NamingEnumeration<SearchResult> page =
        ldap.search(baseDn, filter, controls);

      try {
        while (page.hasMore()) {
          consumer.accept(page.next());
        }
      } finally {
        page.close();
      }

      cookie = null;
      boolean pagingResponseFound = false;

      Control[] responseControls =
        ldap.getResponseControls();

      if (responseControls != null) {
        for (Control control : responseControls) {
          if (control instanceof
            PagedResultsResponseControl response) {

            pagingResponseFound = true;
            cookie = response.getCookie();
          }
        }
      }

      if (!pagingResponseFound) {
        throw new IllegalStateException(
          "LDAP paging response missing; snapshot rejected"
        );
      }

    } while (cookie != null && cookie.length > 0);
  }



  private InitialLdapContext context() throws Exception {
    Hashtable<String, String> environment = new Hashtable<>();

    environment.put(Context.INITIAL_CONTEXT_FACTORY,
      "com.sun.jndi.ldap.LdapCtxFactory");
    environment.put(Context.PROVIDER_URL, url);
    environment.put(Context.SECURITY_AUTHENTICATION, "simple");
    environment.put(Context.SECURITY_PRINCIPAL, bindDn);
    environment.put(Context.SECURITY_CREDENTIALS, bindPassword);

    environment.put("com.sun.jndi.ldap.connect.timeout", "5000");
    environment.put("com.sun.jndi.ldap.read.timeout", "10000");

    environment.put("java.naming.ldap.attributes.binary", "objectGUID");

    return new InitialLdapContext(environment, null);
  }


  private UUID upsertOu(OuObservation observation) {
    return directory.upsertOu(issuer,observation.externalId(),
        DirectoryDnParser.canonicalDn(observation.dn()),observation.parsed().ouPath(),
        observation.parsed().ouName());
  }

  private void validateConfiguration(boolean requireTls) {
    if(pageSize<1 || pageSize>5000 || maxRemovalRatio<0 || maxRemovalRatio>1
        || blank(url)||blank(baseDn)||blank(bindDn)||blank(bindPassword)||blank(issuer)) {
      throw new IllegalStateException("Directory synchronization configuration is incomplete");
    }
    URI parsed=URI.create(url);
    if(requireTls && !"ldaps".equalsIgnoreCase(parsed.getScheme())) {
      throw new IllegalStateException("Directory synchronization requires LDAPS");
    }
  }

  private static void requireCompleteSnapshot(String type,int count) {
    if(count==0) throw new IllegalStateException("Directory returned no "+type);
  }
  private static boolean blank(String value) { return value==null||value.isBlank(); }
  private static String parentOuDn(String dn) throws Exception {
    LdapName name=new LdapName(dn);
    if(name.size()<2) return null;
    LdapName parent=(LdapName)name.getPrefix(name.size()-1);
    return parent.getRdns().stream().anyMatch(rdn->"OU".equalsIgnoreCase(rdn.getType()))
        ? parent.toString():null;
  }
  private static String value(Attributes attributes,String key,String fallback) throws Exception {
    return attributes.get(key)==null?fallback:String.valueOf(attributes.get(key).get());
  }

  private static String guid(Attribute attribute) throws Exception {

    if (attribute == null) {
      throw new IllegalArgumentException(
        "Directory object has no objectGUID");
    }

    Object value = attribute.get();

    if (value instanceof byte[] bytes) {

      if (bytes.length != 16) {
        throw new IllegalArgumentException(
          "Invalid objectGUID length");
      }

      return String.format(
        Locale.ROOT,
        "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
        bytes[3] & 0xff,
        bytes[2] & 0xff,
        bytes[1] & 0xff,
        bytes[0] & 0xff,
        bytes[5] & 0xff,
        bytes[4] & 0xff,
        bytes[7] & 0xff,
        bytes[6] & 0xff,
        bytes[8] & 0xff,
        bytes[9] & 0xff,
        bytes[10] & 0xff,
        bytes[11] & 0xff,
        bytes[12] & 0xff,
        bytes[13] & 0xff,
        bytes[14] & 0xff,
        bytes[15] & 0xff
      );
    }

    return UUID.fromString(
      String.valueOf(value).trim()
    ).toString();
  }


  private record OuObservation(String externalId,String dn,DirectoryDnParser.ParsedUserDn parsed) {}
  private record UserObservation(String externalId,String dn) {}
  private static final class DirectoryReadException extends RuntimeException {
    private DirectoryReadException(Throwable cause) { super(cause); }
  }
}

