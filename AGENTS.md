# qits-edge-service — working notes

Read `README.md` first. This file holds the conventions on top of it. Add to it as they come up.

## Client addresses: what a line may claim (qits-2797)

- **The edge never knows the client's address.** Behind the swarm ingress mesh the socket's peer
  is `10.0.0.2` for everyone, and `X-Forwarded-For` is whatever the client sent. Print a peer
  through `ClientAddress.peer` and a forwarded value through `ClientAddress.forwarded`, so every
  line says `(swarm ingress, not the client)` or `(client-supplied)`. Never make a decision on
  either.
