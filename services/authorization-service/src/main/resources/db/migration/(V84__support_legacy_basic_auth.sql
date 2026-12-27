ALTER TABLE outbound_auth_profile
DROP CONSTRAINT outbound_auth_profile_auth_mode_check;

ALTER TABLE outbound_auth_profile
  ADD CONSTRAINT outbound_auth_profile_auth_mode_check
    CHECK (
        auth_mode IN (
                      'FORWARD_USER_TOKEN',
                      'LEGACY_SERVICE_TOKEN',
                      'LEGACY_BASIC_AUTH'
        )
      );

ALTER TABLE outbound_auth_profile
DROP CONSTRAINT outbound_auth_profile_check;

ALTER TABLE outbound_auth_profile
  ADD CONSTRAINT outbound_auth_profile_check
    CHECK (
          auth_mode = 'FORWARD_USER_TOKEN'

        OR (
                auth_mode = 'LEGACY_SERVICE_TOKEN'
              AND token_connection_ref IS NOT NULL
              AND token_endpoint_path IS NOT NULL
              AND credential_secret_ref IS NOT NULL
              AND credential_transport = 'INTERNAL_LEGACY_HEADER'
            )

        OR (
                auth_mode = 'LEGACY_BASIC_AUTH'
              AND token_connection_ref IS NULL
              AND token_endpoint_path IS NULL
              AND credential_secret_ref IS NOT NULL
              AND btrim(credential_secret_ref) <> ''
              AND request_format = 'HTTP_BASIC'
              AND authorization_scheme = 'Basic'
              AND credential_transport = 'INTERNAL_LEGACY_HEADER'
            )
      );
