package eu.wohlben.qits.edge;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;

/**
 * Where the private edge takes the public certificate from (qits-3257 C1), {@code
 * qits.edge.certificates.*} — see {@link PublicCertificateFetch}.
 */
@ConfigMapping(prefix = "qits.edge.certificates")
public interface CertificatesConfig {

  /**
   * Whether this edge fetches the public certificate from qits-certificates and installs it on the
   * shared volume. Off by default; {@link PrivateVariantConfigSource} turns it on for the private
   * edge alone, the one edge that mounts {@code qits-edge-letsencrypt} read-write.
   */
  @WithDefault("false")
  boolean fetchEnabled();

  /**
   * qits-certificates' API for the certificate with its key: its 8443 TLS listener, by wire alias.
   * The status API is this path plus {@code /status}.
   */
  @WithDefault(
      "https://${QITS_ENVIRONMENT:dev}-qits-certificates:8443/certificates/api/public-certificate")
  String url();

  /** How often the certificate is asked for again once one answer came. */
  @WithDefault("5m")
  Duration poll();

  /** One request's timeout, the token's included. */
  @WithDefault("10s")
  Duration timeout();
}
