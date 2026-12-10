-- qits-3261: the WireGuard tunnel, the tunnel address announcements and the ACME ordering are gone
-- from this service, so their tables go too. Nothing reads them any more.
drop table if exists edge_wireguard_peer;
drop table if exists edge_private_edge_address;
drop table if exists edge_acme_lease;
