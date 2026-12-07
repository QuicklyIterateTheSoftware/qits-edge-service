# qits-edge-service — working notes

Read `README.md` first: it describes what the three edges are and why. This file holds the
conventions on top of it. Add to it as they come up.

## Client addresses: what a line may claim (qits-2797)

- **The public edge never knows the client's address.** `publish_mode: ingress` means the swarm
  mesh SNATs every connection: the socket's peer is `10.0.0.2` for everyone. `X-Forwarded-For` is
  whatever the client sent. Print a peer through `ClientAddress.peer` and a forwarded value through
  `ClientAddress.forwarded`, so every line says `(swarm ingress, not the client)` or
  `(client-supplied)`. Never make a decision on either.
- **The gap is accepted, not open.** Do not add host-mode publishing or a PROXY-protocol front to
  close it here. The real-address fix rides the long-lived L4 holder of epic qits-2826, and it is
  revisited when qits-2749 (onboarding) needs per-address audit or limits. README, "The client
  address", has the reasons.
- **The private edge knows less since edge release 2** (qits-3259 T4.2). qits-gateway terminates
  the tunnel and dials the edge from its own qits-private address, so tunnel peers appear in
  `PeerLog` as `overlay`. The peer identity is in the gateway's flow log. `PeerEndpoints` is off
  with the tunnel; keep it off the shutdown path should the way back turn it on again (qits-2818).
