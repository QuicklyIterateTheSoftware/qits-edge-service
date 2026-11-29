-- idp's signing keys as this edge last fetched them (qits-2829): ONE row, the JWKS document exactly
-- as idp served it. IdpKeys loads it at boot and replaces it on every successful fetch, so a
-- restarted edge still verifies a token idp signed with a key it already knew — above all the
-- deployer's route-table push — while idp is out of reach.
create table edge_idp_key_set (
  id smallint primary key default 1 check (id = 1),
  body text not null,
  fetched_at timestamptz not null);
