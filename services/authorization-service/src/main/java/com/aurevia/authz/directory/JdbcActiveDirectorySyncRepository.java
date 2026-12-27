package com.aurevia.authz.directory;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcActiveDirectorySyncRepository implements ActiveDirectorySyncRepository {
  private final JdbcClient database;
  JdbcActiveDirectorySyncRepository(JdbcClient database) { this.database=database; }

  @Override public void startRun(UUID id) {
    database.sql("insert into directory_sync_run(id,source,status) values(:id,'ACTIVE_DIRECTORY','RUNNING')")
      .param("id",id).update();
  }
  @Override public void completeRun(UUID id,int ous,int users) { database.sql("""
      update directory_sync_run set status='SUCCEEDED',completed_at=now(),
        discovered_ous=:ous,discovered_users=:users where id=:id
      """).param("id",id).param("ous",ous).param("users",users).update(); }
  @Override public void failRun(UUID id,int ous,int users,String safeError) { database.sql("""
      update directory_sync_run set status='FAILED',completed_at=now(),
        discovered_ous=:ous,discovered_users=:users,safe_error=:error where id=:id
      """).param("id",id).param("ous",ous).param("users",users)
      .param("error",safeError).update(); }
  @Override public RemovalStats ouRemovalStats(String issuer,Set<String> ids) {
    int active=database.sql("select count(*) from directory_ou where issuer=:issuer and active")
      .param("issuer",issuer).query(Integer.class).single();
    int missing=database.sql("""
      select count(*) from directory_ou where issuer=:issuer and active
        and external_id<>all(cast(:ids as text[]))
      """).param("issuer",issuer).param("ids",array(ids)).query(Integer.class).single();
    return new RemovalStats(active,missing);
  }

  @Override
  public void lockOuSync(String issuer) {
    database.sql("""
      SELECT 1
      FROM pg_advisory_xact_lock(
        hashtextextended('directory-ou:' || :issuer, 0)
      )
      """)
      .param("issuer", issuer)
      .query(Integer.class)
      .single();
  }

  @Override
  public void lockAccessGroupMutation() {
    database.sql("""
      select 1
      from pg_advisory_xact_lock(
        hashtextextended('kandoo:access-group-mutation',0)
      )
      """)
      .query(Integer.class)
      .single();
  }

  @Override
  public UUID upsertOu(String issuer, String external, String dn, String path, String name) {
    // Prefer the stable Active Directory objectGUID.
    // Fall back to DN for records originally created by Login Sync.
    List<UUID> matches = database.sql("""
        SELECT id
        FROM directory_ou
          WHERE issuer = :issuer
            AND (
              external_id = :external
              OR (
                external_id LIKE 'dn-sha256:%'
                AND lower(external_dn) = lower(:dn)
              )
            )
        FOR UPDATE
        """)
      .param("issuer", issuer)
      .param("external", external)
      .param("dn", dn)
      .query(UUID.class)
      .list();

    if (matches.size() > 1) {
      throw new IllegalStateException("Conflicting OU identities detected");
    }

    if (!matches.isEmpty()) {
      UUID id = matches.getFirst();
      database.sql("""
        UPDATE directory_ou
        SET external_id = :external,
            external_dn = :dn,
            external_path = :path,
            name = :name,
            active = true,
            last_synced_at = now(),
            updated_at = now(),
            version = version + 1
        WHERE id = :id
        """)
        .param("id", id)
        .param("external", external)
        .param("dn", dn)
        .param("path", path)
        .param("name", name)
        .update();
      return id;
    }

    return database.sql("""
      INSERT INTO directory_ou(issuer, external_id, external_dn, external_path, name)
      VALUES (:issuer, :external, :dn, :path, :name)
      RETURNING id
      """)
      .param("issuer", issuer)
      .param("external", external)
      .param("dn", dn)
      .param("path", path)
      .param("name", name)
      .query(UUID.class)
      .single();
  }
  @Override public void updateOuParent(UUID id,UUID parent) {
    database.sql("update directory_ou set parent_ou_id=:parent where id=:id")
      .param("id",id).param("parent",parent).update();
  }
  @Override public void deactivateMissingOus(String issuer,Set<String> ids) { database.sql("""
      update directory_ou set active=false,updated_at=now(),version=version+1
      where issuer=:issuer and active and external_id<>all(cast(:ids as text[]))
      """).param("issuer",issuer).param("ids",array(ids)).update(); }
  @Override public List<UUID> linkedUsers(String issuer,String external) { return database.sql("""
      select distinct u.id from app_user u join external_identity e on e.user_id=u.id
      where e.issuer=:issuer and u.directory_external_id=:external
      """).param("issuer",issuer).param("external",external).query(UUID.class).list(); }

  @Override
  public RemovalStats userRemovalStats(
    String issuer, Set<String> ids) {

    int active = database.sql("""
      SELECT count(DISTINCT a.user_id)
      FROM user_ou_assignment a
      JOIN app_user u ON u.id = a.user_id
      JOIN directory_ou o ON o.id = a.ou_id
      WHERE o.issuer = :issuer
        AND a.active
        AND a.source = 'ACTIVE_DIRECTORY'
        AND u.directory_external_id IS NOT NULL
        AND EXISTS (
          SELECT 1
          FROM external_identity e
          WHERE e.user_id = u.id
            AND e.issuer = :issuer
        )
      """)
      .param("issuer", issuer)
      .query(Integer.class)
      .single();

    int missing = database.sql("""
      SELECT count(DISTINCT a.user_id)
      FROM user_ou_assignment a
      JOIN app_user u ON u.id = a.user_id
      JOIN directory_ou o ON o.id = a.ou_id
      WHERE o.issuer = :issuer
        AND a.active
        AND a.source = 'ACTIVE_DIRECTORY'
        AND u.directory_external_id IS NOT NULL
        AND u.directory_external_id <> ALL(
          CAST(:ids AS text[])
        )
        AND EXISTS (
          SELECT 1
          FROM external_identity e
          WHERE e.user_id = u.id
            AND e.issuer = :issuer
        )
      """)
      .param("issuer", issuer)
      .param("ids", array(ids))
      .query(Integer.class)
      .single();

    return new RemovalStats(active, missing);
  }


  @Override
  public List<UUID> deactivateMissingUserAssignments(
    String issuer, Set<String> ids) {

    return database.sql("""
      UPDATE user_ou_assignment a
      SET active = false,
          removed_at = now(),
          updated_at = now()
      FROM app_user u, directory_ou o
      WHERE u.id = a.user_id
        AND o.id = a.ou_id
        AND o.issuer = :issuer
        AND a.active
        AND a.source = 'ACTIVE_DIRECTORY'
        AND (
          o.active = false
          OR (
            u.directory_external_id IS NOT NULL
            AND u.directory_external_id <> ALL(
              CAST(:ids AS text[])
            )
            AND EXISTS (
              SELECT 1
              FROM external_identity e
              WHERE e.user_id = u.id
                AND e.issuer = :issuer
            )
          )
        )
      RETURNING a.user_id
      """)
      .param("issuer", issuer)
      .param("ids", array(ids))
      .query(UUID.class)
      .list()
      .stream()
      .distinct()
      .toList();
  }


  @Override
  public List<UUID> usersForOuRecalculation() {

    return database.sql("""
      SELECT user_id
      FROM user_ou_assignment
      WHERE active
        AND source = 'ACTIVE_DIRECTORY'

      UNION

      SELECT user_id
      FROM effective_group_membership
      WHERE active
        AND source_type = 'OU_RULE'

      ORDER BY user_id
      """)
      .query(UUID.class)
      .list();
  }


  private static String[] array(Set<String> values) { return values.toArray(String[]::new); }
}

